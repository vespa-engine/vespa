// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "filechunk.h"

#include "data_store_file_chunk_stats.h"
#include "randreaders.h"
#include "summaryexceptions.h"

#include <vespa/check_require.h>
#include <vespa/fastos/file.h>
#include <vespa/searchlib/util/disk_space_calculator.h>
#include <vespa/searchlib/util/filekit.h>
#include <vespa/vespalib/data/databuffer.h>
#include <vespa/vespalib/data/fileheader.h>
#include <vespa/vespalib/objects/nbostream.h>
#include <vespa/vespalib/stllike/asciistream.h>
#include <vespa/vespalib/util/executor.h>
#include <vespa/vespalib/util/lambdatask.h>

#include <vespa/vespalib/util/arrayqueue.hpp>

#include <charconv>
#include <exception>
#include <filesystem>
#include <format>
#include <future>
#include <system_error>

#include <vespa/log/logf.h>
LOG_SETUP(".search.filechunk");

using vespalib::CpuUsage;
using vespalib::GenerationGuard;
using vespalib::GenericHeader;

namespace search {

namespace {

constexpr size_t  ALIGNMENT = 0x1000;
constexpr size_t  ENTRY_BIAS_SIZE = 8;
const std::string DOC_ID_LIMIT_KEY("docIdLimit");

} // namespace

FileChunk::ChunkInfo::ChunkInfo(uint64_t offset, uint32_t size, uint64_t lastSerial) noexcept
    : _lastSerial(lastSerial), _offset(offset), _size(size) {
    CHECK(valid());
}

std::string FileChunk::NameId::createName(const std::string& baseName) const {
    vespalib::asciistream os;
    os << baseName << '/' << vespalib::setfill('0') << vespalib::setw(19) << getId();
    return os.str();
}

std::optional<FileChunk::NameId> FileChunk::NameId::from_filename(const std::string& filename) {
    auto dot_pos = filename.find('.');
    if (dot_pos != std::string::npos) {
        uint64_t val = 0;
        auto     result = std::from_chars(filename.data(), filename.data() + dot_pos, val, 10);
        if (result.ec == std::errc{} && result.ptr == filename.data() + dot_pos) {
            return NameId(val);
        }
    }
    return std::nullopt;
}

std::string FileChunk::createIdxFileName(const std::string& name) {
    return name + ".idx";
}

std::string FileChunk::createDatFileName(const std::string& name) {
    return name + ".dat";
}

FileChunk::FileChunk(FileId fileId, NameId nameId, const std::string& baseName, const TuneFileSummary& tune,
                     const IBucketizer* bucketizer)
    : _fileId(fileId),
      _nameId(nameId),
      _name(nameId.createName(baseName)),
      _erasedCount(0),
      _erasedBytes(0),
      _diskFootprint(0),
      _size_on_disk(0),
      _sumNumBuckets(0),
      _numChunksWithBuckets(0),
      _numUniqueBuckets(0),
      _file(),
      _bucketizer(bucketizer),
      _addedBytes(0),
      _tune(tune),
      _dataFileName(createDatFileName(_name)),
      _idxFileName(createIdxFileName(_name)),
      _chunkInfo(),
      _lastPersistedSerialNum(0),
      _dataHeaderLen(0u),
      _idxHeaderLen(0u),
      _numLids(0),
      _docIdLimit(std::numeric_limits<uint32_t>::max()),
      _modificationTime() {
    FastOS_File dataFile(_dataFileName.c_str());
    if (dataFile.OpenReadOnly()) {
        if (!dataFile.Sync()) {
            throw SummaryException("Failed syncing dat file", dataFile, VESPA_STRLOC);
        }
        DiskSpaceCalculator calc;
        _diskFootprint.fetch_add(dataFile.getSize(), std::memory_order_relaxed);
        _size_on_disk.fetch_add(calc(dataFile.getSize()), std::memory_order_relaxed);
        FastOS_File idxFile(_idxFileName.c_str());
        if (idxFile.OpenReadOnly()) {
            if (!idxFile.Sync()) {
                throw SummaryException("Failed syncing idx file", idxFile, VESPA_STRLOC);
            }
            _diskFootprint.fetch_add(idxFile.getSize(), std::memory_order_relaxed);
            _size_on_disk.fetch_add(calc(idxFile.getSize()), std::memory_order_relaxed);
            _modificationTime = FileKit::getModificationTime(_idxFileName);
        } else {
            throw SummaryException("Failed opening idx file", idxFile, VESPA_STRLOC);
        }
    }
}

FileChunk::~FileChunk() = default;

void FileChunk::addNumBuckets(size_t numBucketsInChunk) {
    _sumNumBuckets += numBucketsInChunk;
    if (numBucketsInChunk != 0) {
        ++_numChunksWithBuckets;
    }
}

void FileChunk::TmpChunkMeta::fill(vespalib::nbostream& is) {
    resize(getNumEntries());
    for (LidMeta& lm : *this) {
        lm.deserialize(is);
    }
}

void FileChunk::erase() {
    _file.reset();
    std::filesystem::remove(std::filesystem::path(_idxFileName));
    std::filesystem::remove(std::filesystem::path(_dataFileName));
}

void FileChunk::updateLidMap(const unique_lock& guard, ISetLid& ds, uint64_t serialNum, uint32_t docIdLimit) {
    CHECK(_chunkInfo.empty());

    FastOS_File idxFile(_idxFileName.c_str());
    idxFile.enableMemoryMap(0);
    if (!idxFile.OpenReadOnly()) {
        LOG_ABORT("should not reach here");
    }
    if (!idxFile.IsMemoryMapped()) {
        CHECK(idxFile.getSize() == 0);
        return;
    }
    const int64_t fileSize = idxFile.getSize();
    if (_idxHeaderLen == 0) {
        _idxHeaderLen = readIdxHeader(idxFile, _docIdLimit);
    }
    BucketDensityComputer globalBucketMap(_bucketizer);
    // Guard comes from the same bucketizer so the same guard can be used
    // for both local and global BucketDensityComputer
    auto                bucketizerGuard = globalBucketMap.getGuard();
    vespalib::nbostream is(static_cast<const char*>(idxFile.MemoryMapPtr(0)) + _idxHeaderLen,
                           fileSize - _idxHeaderLen);
    for (size_t count = 0; !is.empty() && is.good(); count++) {
        const int64_t lastKnownGoodPos = _idxHeaderLen + is.rp();
        TmpChunkMeta  chunkMeta;
        try {
            chunkMeta.deserialize(is);
            chunkMeta.fill(is);
            if ((count == 0) && (chunkMeta.getLastSerial() < serialNum)) {
                LOGF(warning,
                     "last serial num({}) from previous file is bigger than my first({}). "
                     "That is odd.Current filename is '{}'",
                     serialNum, chunkMeta.getLastSerial(), _idxFileName);
                serialNum = chunkMeta.getLastSerial();
            }
            CHECK(serialNum <= chunkMeta.getLastSerial());
            serialNum = handleChunk(guard, ds, docIdLimit, bucketizerGuard, globalBucketMap, chunkMeta);
            CHECK(serialNum >= _lastPersistedSerialNum.load(std::memory_order_relaxed));
            _lastPersistedSerialNum.store(serialNum, std::memory_order_relaxed);
        } catch (const vespalib::IllegalStateException& e) {
            LOGF(warning, "Exception deserializing idx file : {}", e.what());
            LOGF(warning, "File '{}' seems to be partially truncated. Will truncate from size={} to {}", _idxFileName,
                 fileSize, lastKnownGoodPos);
            FastOS_File toTruncate(_idxFileName.c_str());
            if (toTruncate.OpenReadWrite()) {
                if (toTruncate.SetSize(lastKnownGoodPos)) {
                } else {
                    throw SummaryException("SetSize() failed.", toTruncate, VESPA_STRLOC);
                }
            } else {
                throw SummaryException("Open for truncation failed.", toTruncate, VESPA_STRLOC);
            }
            break;
        }
    }
    _numUniqueBuckets = globalBucketMap.getNumBuckets();
}

uint64_t FileChunk::handleChunk(const unique_lock& guard, ISetLid& ds, uint32_t docIdLimit,
                                const GenerationGuard& bucketizerGuard, BucketDensityComputer& globalBucketMap,
                                const TmpChunkMeta& chunkMeta) {
    BucketDensityComputer bucketMap(_bucketizer);
    for (size_t i(0), m(chunkMeta.getNumEntries()); i < m; i++) {
        const LidMeta& lidMeta(chunkMeta[i]);
        if (lidMeta.getLid() < docIdLimit) {
            if (_bucketizer && (lidMeta.size() > 0)) {
                document::BucketId bucketId = _bucketizer->getBucketOf(bucketizerGuard, lidMeta.getLid());
                bucketMap.recordLid(bucketId);
                globalBucketMap.recordLid(bucketId);
            }
            ds.setLid(guard, lidMeta.getLid(), LidInfo(getFileId().getId(), _chunkInfo.size(), lidMeta.size()));
            _numLids++;
        } else {
            remove(lidMeta.getLid(), lidMeta.size());
        }
        _addedBytes.store(getAddedBytes() + adjustSize(lidMeta.size()), std::memory_order_relaxed);
    }
    uint64_t serialNum = chunkMeta.getLastSerial();
    addNumBuckets(bucketMap.getNumBuckets());
    _chunkInfo.emplace_back(chunkMeta.getOffset(), chunkMeta.getSize(), chunkMeta.getLastSerial());
    return serialNum;
}

void FileChunk::enableRead() {
    if (_tune._randRead.getWantDirectIO()) {
        LOGF(debug, "enableRead(): DirectIORandRead: file='{}'", _dataFileName);
        _file = std::make_unique<DirectIORandRead>(_dataFileName);
    } else if (_tune._randRead.getWantMemoryMap()) {
        const int mmapFlags(_tune._randRead.getMemoryMapFlags());
        const int fadviseOptions(_tune._randRead.getAdvise());
        if (frozen()) {
            LOGF(debug, "enableRead(): MMapRandRead: file='{}'", _dataFileName);
            _file = std::make_unique<MMapRandRead>(_dataFileName, mmapFlags, fadviseOptions);
        } else {
            LOGF(debug, "enableRead(): MMapRandReadDynamic: file='{}'", _dataFileName);
            _file = std::make_unique<MMapRandReadDynamic>(_dataFileName, mmapFlags, fadviseOptions);
        }
    } else {
        LOGF(debug, "enableRead(): NormalRandRead: file='{}'", _dataFileName);
        _file = std::make_unique<NormalRandRead>(_dataFileName);
    }
    _dataHeaderLen = readDataHeader(*_file);
    if (_dataHeaderLen == 0u) {
        throw std::runtime_error(std::format("bad file header: {}", _dataFileName));
    }
}

size_t FileChunk::adjustSize(size_t sz) {
    return sz + ENTRY_BIAS_SIZE;
}
void FileChunk::remove(uint32_t lid, uint32_t size) {
    (void)lid;
    _erasedCount.store(getErasedCount() + 1, std::memory_order_relaxed);
    _erasedBytes.store(getErasedBytes() + adjustSize(size), std::memory_order_relaxed);
}

uint64_t FileChunk::getLastPersistedSerialNum() const {
    return _lastPersistedSerialNum.load(std::memory_order_relaxed);
}

vespalib::system_time FileChunk::getModificationTime() const {
    return _modificationTime;
}

namespace {

struct FixedParams {
    const IGetLid&             db;
    IWriteData&                dest;
    const GenerationGuard&     lidReadGuard;
    uint32_t                   fileId;
    IFileChunkVisitorProgress* visitorProgress;
};

void append_chunk_entries(FixedParams& args, Chunk::UP chunk) {
    const Chunk::LidList ll(chunk->getUniqueLids());
    for (const Chunk::Entry& e : ll) {
        LidInfo lidInfo(args.fileId, chunk->getId(), e.netSize());
        if (args.db.getLid(args.lidReadGuard, e.getLid()) == lidInfo) {
            auto guard(args.db.getLidGuard(e.getLid()));
            if (args.db.getLid(args.lidReadGuard, e.getLid()) == lidInfo) {
                // I am still in use, so I need to be taken care of.
                vespalib::ConstBufferRef data(chunk->getLid(e.getLid()));
                args.dest.write(std::move(guard), chunk->getId(), e.getLid(), data);
            }
        }
    }
    if (args.visitorProgress != nullptr) {
        args.visitorProgress->updateProgress();
    }
}

/*
 * Wrapper for future unique pointer to chunk that drains the
 * pending task if the future is still valid at destruction time.
 */
class FutureChunk {
    std::future<std::unique_ptr<Chunk>> _future;
    uint32_t                            _chunk_size;

public:
    FutureChunk(std::future<std::unique_ptr<Chunk>> future, uint32_t chunk_size_in)
        : _future(std::move(future)), _chunk_size(chunk_size_in) {}
    FutureChunk(const FutureChunk&) = delete;
    FutureChunk(FutureChunk&&) = default;
    ~FutureChunk() {
        if (_future.valid()) {
            _future.wait();
        }
    }
    [[nodiscard]] std::unique_ptr<Chunk> get() { return _future.get(); }
    [[nodiscard]] uint32_t chunk_size() const noexcept { return _chunk_size; }
    [[nodiscard]] bool is_ready() const noexcept { return _future.wait_for(0s) == std::future_status::ready; }
};

} // namespace

void FileChunk::appendTo(vespalib::Executor& executor, const IGetLid& db, IWriteData& dest, uint32_t numChunks,
                         IFileChunkVisitorProgress* visitorProgress, vespalib::CpuUsage::Category cpu_category) {
    CHECK(frozen() || visitorProgress);
    auto lidReadGuard(db.getLidReadGuard());
    CHECK(numChunks <= getNumChunks());
    FixedParams                       fixedParams = {db, dest, lidReadGuard, getFileId().getId(), visitorProgress};
    size_t                            limit = std::thread::hardware_concurrency();
    vespalib::ArrayQueue<FutureChunk> queue;
    size_t inflight_bytes = 0;         // Current inflight compressed data, is more when decompressed
    size_t max_inflight_bytes = 32_Mi; // Max inflight compressed data
    for (size_t chunkId(0); chunkId < numChunks; chunkId++) {
        uint32_t chunk_size = get_chunk_info(chunkId).getSize();
        while (!queue.empty() && (queue.size() >= limit || inflight_bytes + chunk_size > max_inflight_bytes ||
                                  queue.front().is_ready()))
        {
            append_chunk_entries(fixedParams, queue.front().get());
            inflight_bytes -= queue.front().chunk_size();
            queue.pop();
        }

        std::promise<Chunk::UP> promisedChunk;
        FutureChunk             futureChunk(promisedChunk.get_future(), chunk_size);
        auto task = vespalib::makeLambdaTask([promise = std::move(promisedChunk), chunkId, this]() mutable {
            const ChunkInfo cInfo(get_chunk_info(chunkId));
            try {
                vespalib::DataBuffer whole(0ul, ALIGNMENT);
                FileRandRead::FSP    keepAlive(_file->read(cInfo.getOffset(), whole, cInfo.getSize()));
                promise.set_value(std::make_unique<Chunk>(chunkId, whole.getData(), whole.getDataLen()));
            } catch (std::exception& e) {
                promise.set_exception(std::make_exception_ptr(std::runtime_error(
                    std::string("File '") + _dataFileName + "', offset " + std::to_string(cInfo.getOffset()) +
                    ", len " + std::to_string(cInfo.getSize()) + ", chunkId " + std::to_string(chunkId) + " : " +
                    e.what())));
            }
        });
        executor.execute(CpuUsage::wrap(std::move(task), cpu_category));
        inflight_bytes += futureChunk.chunk_size();
        queue.push(std::move(futureChunk));
    }
    while (!queue.empty()) {
        append_chunk_entries(fixedParams, queue.front().get());
        inflight_bytes -= queue.front().chunk_size();
        queue.pop();
    }
    CHECK(inflight_bytes == 0);
    dest.close();
}

void FileChunk::read(LidInfoWithLidV::const_iterator begin, size_t count, IBufferVisitor& visitor) const {
    if (count == 0) {
        return;
    }
    uint32_t prevChunk = begin->getChunkId();
    uint32_t start(0);
    for (size_t i(0); i < count; i++) {
        const LidInfoWithLid& li = *(begin + i);
        if (li.getChunkId() != prevChunk) {
            ChunkInfo ci = _chunkInfo[prevChunk];
            read(begin + start, i - start, ci, visitor);
            prevChunk = li.getChunkId();
            start = i;
        }
    }
    ChunkInfo ci = _chunkInfo[prevChunk];
    read(begin + start, count - start, ci, visitor);
}

void FileChunk::read(LidInfoWithLidV::const_iterator begin, size_t count, ChunkInfo ci,
                     IBufferVisitor& visitor) const {
    vespalib::DataBuffer whole(0ul, ALIGNMENT);
    FileRandRead::FSP    keepAlive = _file->read(ci.getOffset(), whole, ci.getSize());
    Chunk                chunk(begin->getChunkId(), whole.getData(), whole.getDataLen());
    for (size_t i(0); i < count; i++) {
        const LidInfoWithLid&    li = *(begin + i);
        vespalib::ConstBufferRef buf = chunk.getLid(li.getLid());
        if (buf.size() != 0) {
            visitor.visit(li.getLid(), buf);
        }
    }
}

ssize_t FileChunk::read(uint32_t lid, SubChunkId chunkId, vespalib::DataBuffer& buffer) const {
    return (chunkId < _chunkInfo.size()) ? read(lid, chunkId, _chunkInfo[chunkId], buffer) : -1;
}

void FileChunk::prefetch(SubChunkId chunkId) const {
    if (frozen() && (chunkId < _chunkInfo.size())) {
        _file->prefetch(_chunkInfo[chunkId].getOffset(), _chunkInfo[chunkId].getSize());
    }
}

ssize_t FileChunk::read(uint32_t lid, SubChunkId chunkId, const ChunkInfo& chunkInfo,
                        vespalib::DataBuffer& buffer) const {
    vespalib::DataBuffer whole(0ul, ALIGNMENT);
    FileRandRead::FSP    keepAlive(_file->read(chunkInfo.getOffset(), whole, chunkInfo.getSize()));
    Chunk                chunk(chunkId, whole.getData(), whole.getDataLen());
    return chunk.read(lid, buffer);
}

uint64_t FileChunk::readDataHeader(FileRandRead& datFile) {
    uint64_t dataHeaderLen(0);
    int64_t  fileSize = datFile.getSize();
    uint32_t hl = GenericHeader::getMinSize();
    if (fileSize >= hl) {
        vespalib::DataBuffer h(hl, ALIGNMENT);
        datFile.read(0, h, hl);
        GenericHeader::BufferReader rd(h);
        uint32_t                    headerLen = GenericHeader::readSize(rd);
        if (headerLen <= fileSize) {
            dataHeaderLen = headerLen;
        }
    }
    return dataHeaderLen;
}

uint64_t FileChunk::readIdxHeader(FastOS_FileInterface& idxFile, uint32_t& docIdLimit) {
    int64_t  fileSize = idxFile.getSize();
    uint32_t hl = GenericHeader::getMinSize();
    uint64_t idxHeaderLen = 0;
    if (fileSize >= hl) {
        GenericHeader::MMapReader rd(static_cast<const char*>(idxFile.MemoryMapPtr(0)), hl);
        uint32_t                  headerLen = GenericHeader::readSize(rd);
        if (headerLen <= fileSize) {
            idxHeaderLen = headerLen;
        }
    }
    if (idxHeaderLen == 0u) {
        throw SummaryException("bad file header", idxFile, VESPA_STRLOC);
    }
    GenericHeader::MMapReader reader(static_cast<const char*>(idxFile.MemoryMapPtr(0)), idxHeaderLen);
    GenericHeader             header;
    header.read(reader);
    docIdLimit = readDocIdLimit(header);
    return idxHeaderLen;
}

uint32_t FileChunk::readDocIdLimit(vespalib::GenericHeader& header) {
    if (header.hasTag(DOC_ID_LIMIT_KEY)) {
        return header.getTag(DOC_ID_LIMIT_KEY).asInteger();
    } else {
        return std::numeric_limits<uint32_t>::max();
    }
}

void FileChunk::writeDocIdLimit(vespalib::GenericHeader& header, uint32_t docIdLimit) {
    header.putTag(vespalib::GenericHeader::Tag(DOC_ID_LIMIT_KEY, docIdLimit));
}

void FileChunk::verify(bool reportOnly) const {
    (void)reportOnly;
    LOGF(info, "Verifying file '{}' with fileid '{}'. erased-count='{}' and erased-bytes='{}'. diskFootprint='{}'",
         _name, _fileId.getId(), getErasedCount(), getErasedBytes(), _diskFootprint.load(std::memory_order_relaxed));
    uint64_t lastSerial(0);
    size_t   chunkId(0);
    bool     errorInPrev(false);
    for (const ChunkInfo& ci : _chunkInfo) {
        vespalib::DataBuffer whole(0ul, ALIGNMENT);
        FileRandRead::FSP    keepAlive(_file->read(ci.getOffset(), whole, ci.getSize()));
        try {
            Chunk chunk(chunkId++, whole.getData(), whole.getDataLen());
            CHECK(chunk.getLastSerial() >= lastSerial);
            lastSerial = chunk.getLastSerial();
            if (errorInPrev) {
                LOGF(error, "Last serial number in first good chunk is {}", chunk.getLastSerial());
                errorInPrev = false;
            }
        } catch (const std::exception& e) {
            LOGF(error,
                 "Errors in chunk number {}/{} at file offset {} and size {}. "
                 "Last known good serial number = {}\n.Got Exception : {}",
                 chunkId, _chunkInfo.size(), ci.getOffset(), ci.getSize(), lastSerial, e.what());
            errorInPrev = true;
        }
    }
}

uint32_t FileChunk::getNumChunks() const {
    return _chunkInfo.size();
}

FileChunk::ChunkInfo FileChunk::get_chunk_info(uint32_t chunk_id) const {
    CHECK(chunk_id < _chunkInfo.size());
    return _chunkInfo[chunk_id];
}

size_t FileChunk::getDiskFootprint() const {
    return _diskFootprint.load(std::memory_order_relaxed);
}

uint64_t FileChunk::get_size_on_disk() const {
    return _size_on_disk.load(std::memory_order_relaxed);
}

size_t FileChunk::getMemoryFootprint() const {
    // The memory footprint does not vary before or after flush
    // Once frozen, there is no variable component.
    // It is all captured by getMemoryMetaFootprint()
    return 0;
}

size_t FileChunk::getMemoryMetaFootprint() const {
    return sizeof(*this) + _chunkInfo.capacity() * sizeof(ChunkInfoVector::value_type);
}

vespalib::MemoryUsage FileChunk::getMemoryUsage() const {
    vespalib::MemoryUsage result;
    result.incAllocatedBytes(sizeof(*this));
    result.incUsedBytes(sizeof(*this));
    result.incAllocatedBytes(_chunkInfo.capacity() * sizeof(ChunkInfoVector::value_type));
    result.incUsedBytes(_chunkInfo.size() * sizeof(ChunkInfoVector::value_type));
    return result;
}

bool FileChunk::isIdxFileEmpty(const std::string& name) {
    std::string fileName(name + ".idx");
    FastOS_File idxFile(fileName.c_str());
    idxFile.enableMemoryMap(0);
    if (idxFile.OpenReadOnly()) {
        if (idxFile.IsMemoryMapped()) {
            int64_t  fileSize = idxFile.getSize();
            uint32_t docIdLimit = std::numeric_limits<uint32_t>::max();
            int64_t  idxHeaderLen = FileChunk::readIdxHeader(idxFile, docIdLimit);
            return fileSize <= idxHeaderLen;
        } else if (idxFile.getSize() == 0u) {
            return true;
        } else {
            throw SummaryException("Failed opening idx file for memory-mapping", idxFile, VESPA_STRLOC);
        }
    } else {
        throw SummaryException("Failed opening idx file readonly ", idxFile, VESPA_STRLOC);
    }
}

void FileChunk::eraseIdxFile(const std::string& name) {
    std::string fileName(createIdxFileName(name));
    std::filesystem::remove(std::filesystem::path(fileName));
}

void FileChunk::eraseDatFile(const std::string& name) {
    std::string fileName(createDatFileName(name));
    std::filesystem::remove(std::filesystem::path(fileName));
}

DataStoreFileChunkStats FileChunk::getStats() const {
    uint64_t diskFootprint = getDiskFootprint();
    uint64_t size_on_disk = get_size_on_disk();
    uint64_t diskBloat = getDiskBloat();
    double   bucketSpread = getBucketSpread();
    uint64_t serialNum = getLastPersistedSerialNum();
    uint32_t docIdLimit = getDocIdLimit();
    uint64_t nameId = getNameId().getId();
    return {diskFootprint, size_on_disk, diskBloat, bucketSpread, serialNum, serialNum, docIdLimit, nameId};
}

} // namespace search
