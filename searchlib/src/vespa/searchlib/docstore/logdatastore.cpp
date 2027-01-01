// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "logdatastore.h"

#include "compacter.h"
#include "storebybucket.h"

#include <vespa/check_require.h>
#include <vespa/searchlib/util/disk_space_calculator.h>
#include <vespa/vespalib/data/fileheader.h>
#include <vespa/vespalib/stllike/asciistream.h>
#include <vespa/vespalib/util/benchmark_timer.h>
#include <vespa/vespalib/util/cpu_usage.h>
#include <vespa/vespalib/util/exceptions.h>
#include <vespa/vespalib/util/size_literals.h>

#include <vespa/vespalib/stllike/hash_map.hpp>

#include <filesystem>
#include <format>
#include <thread>

#include <vespa/log/logf.h>
LOG_SETUP(".searchlib.docstore.logdatastore");

namespace fs = std::filesystem;

namespace search {

namespace {
constexpr size_t   DEFAULT_MAX_FILESIZE = 256_Mi;
constexpr uint32_t DEFAULT_MAX_LIDS_PER_FILE = 1_Mi;
} // namespace

using common::FileHeaderContext;
using docstore::BucketCompacter;
using docstore::StoreByBucket;
using document::BucketId;
using namespace std::literals;
using std::runtime_error;
using vespalib::CpuUsage;
using vespalib::Generation;
using vespalib::getErrorString;
using vespalib::getLastErrorString;
using vespalib::IllegalStateException;
using vespalib::to_string;

using CpuCategory = CpuUsage::Category;

LogDataStore::Config::Config()
    : _maxFileSize(DEFAULT_MAX_FILESIZE),
      _maxBucketSpread(2.5),
      _minFileSizeFactor(0.2),
      _maxNumLids(DEFAULT_MAX_LIDS_PER_FILE),
      _compactCompression(CompressionConfig::LZ4),
      _fileConfig() {
}

bool LogDataStore::Config::operator==(const Config& rhs) const {
    return (_maxBucketSpread == rhs._maxBucketSpread) && (_maxFileSize == rhs._maxFileSize) &&
           (_minFileSizeFactor == rhs._minFileSizeFactor) && (_compactCompression == rhs._compactCompression) &&
           (_fileConfig == rhs._fileConfig);
}

class LogDataStore::FileChunkHolder {
private:
    LogDataStore& _store;
    FileId        _fileId;

public:
    FileChunkHolder(LogDataStore& store, FileId fileId) : _store(store), _fileId(fileId) {}
    ~FileChunkHolder() { _store.unholdFileChunk(_fileId); }
};

LogDataStore::LogDataStore(vespalib::Executor& executor, const std::string& dirName, const Config& config,
                           const GrowStrategy& growStrategy, const TuneFileSummary& tune,
                           const FileHeaderContext& fileHeaderContext, transactionlog::SyncProxy& tlSyncer,
                           IBucketizer::SP bucketizer, bool readOnly)
    : IDataStore(dirName),
      _config(config),
      _tune(tune),
      _fileHeaderContext(fileHeaderContext),
      _genHandler(),
      _lidInfo(growStrategy),
      _fileChunks(),
      _current_nameids(),
      _holdFileChunks(),
      _active(0),
      _prevActive(FileId::active()),
      _updateLock(),
      _update_cond(),
      _readOnly(readOnly),
      _executor(executor),
      _initFlushSyncToken(0),
      _tlSyncer(tlSyncer),
      _bucketizer(std::move(bucketizer)),
      _currentlyCompacting(),
      _compactLidSpaceGeneration(),
      _last_name_id(0),
      _frozen_prev_modification_time(),
      _frozen_prev_persisted_serial_num(0) {
    // Reserve space for 2TB summary in order to avoid locking.
    // Even if we have reserved 16 bits for file id there is no chance that we will even get close to that.
    // Size of files grows with disk size, so 16k files should be more than sufficient.
    // File ids are reused so there should be no chance of running empty.
    static_assert(LidInfo::getFileIdLimit() == 65536u);
    _fileChunks.reserve(16_Ki);

    preload();
    updateLidMap(getLastFileChunkDocIdLimit());
    updateSerialNum();
    on_freeze_prev_active();
}

void LogDataStore::reconfigure(const Config& config) {
    _config = config;
}

void LogDataStore::updateSerialNum() {
    std::unique_lock guard(_updateLock);
    if (getPrevActive(guard) != nullptr) {
        if (getActive(guard).getSerialNum() < getPrevActive(guard)->getLastPersistedSerialNum()) {
            getActive(guard).setSerialNum(getPrevActive(guard)->getLastPersistedSerialNum());
        }
    }
}

void LogDataStore::on_freeze_prev_active() {
    std::unique_lock guard(_updateLock);
    auto*            prev = getPrevActive(guard);
    if (prev != nullptr) {
        _frozen_prev_modification_time = prev->getModificationTime();
        _frozen_prev_persisted_serial_num = prev->getLastPersistedSerialNum();
    }
    if (!isReadOnly()) {
        getActive(guard).enable_flush_pending_chunks();
    }
    _prevActive = FileId::active();
    _update_cond.notify_all();
}

bool LogDataStore::wait_for_prev_active(MonitorGuard& guard) {
    if (_prevActive != FileId::active()) {
        // Wait for previous active chunk to be flushed and frozen
        auto wait_start_prev_active = _prevActive;
        while (wait_start_prev_active == _prevActive) {
            _update_cond.wait(guard);
        }
        return true;
    }
    return false;
}

LogDataStore::~LogDataStore() {
    // Must be called before ending threads as there are sanity checks.
    _fileChunks.clear();
    _genHandler.update_oldest_used_generation();
    _lidInfo.reclaim_memory(_genHandler.get_oldest_used_generation());
}

void LogDataStore::updateLidMap(uint32_t lastFileChunkDocIdLimit) {
    uint64_t         lastSerialNum(0);
    std::unique_lock guard(_updateLock);
    for (size_t i = 0; i < _fileChunks.size(); ++i) {
        FileChunk::UP& chunk = _fileChunks[i];
        bool           lastChunk = ((i + 1) == _fileChunks.size());
        uint32_t       docIdLimit = lastChunk ? std::numeric_limits<uint32_t>::max() : lastFileChunkDocIdLimit;
        chunk->updateLidMap(guard, *this, lastSerialNum, docIdLimit);
        lastSerialNum = chunk->getLastPersistedSerialNum();
    }
}

void LogDataStore::read(const LidVector& lids, IBufferVisitor& visitor) const {
    LidInfoWithLidV orderedLids;
    auto            guard(_genHandler.takeGuard());
    for (uint32_t lid : lids) {
        if (lid < getDocIdLimit()) {
            LidInfo li = vespalib::atomic::load_ref_acquire(_lidInfo.acquire_elem_ref(lid));
            if (!li.empty() && li.valid()) {
                orderedLids.emplace_back(li, lid);
            }
        }
    }
    if (orderedLids.empty()) {
        return;
    }

    std::sort(orderedLids.begin(), orderedLids.end());
    uint32_t prevFile = orderedLids[0].getFileId();
    uint32_t start = 0;
    for (size_t curr(1); curr < orderedLids.size(); curr++) {
        const LidInfoWithLid& li = orderedLids[curr];
        if (prevFile != li.getFileId()) {
            const FileChunk& fc(*_fileChunks[prevFile]);
            fc.read(orderedLids.begin() + start, curr - start, visitor);
            start = curr;
            prevFile = li.getFileId();
        }
    }
    const FileChunk& fc(*_fileChunks[prevFile]);
    fc.read(orderedLids.begin() + start, orderedLids.size() - start, visitor);
}

void LogDataStore::prefetch(const LidVector& lids) const {
    auto guard(_genHandler.takeGuard());
    for (uint32_t lid : lids) {
        if (lid < getDocIdLimit()) {
            LidInfo li = vespalib::atomic::load_ref_acquire(_lidInfo.acquire_elem_ref(lid));
            if (!li.empty() && li.valid()) {
                _fileChunks[li.getFileId()]->prefetch(li.getChunkId());
            }
        }
    }
}

ssize_t LogDataStore::read(uint32_t lid, vespalib::DataBuffer& buffer) const {
    ssize_t sz(0);
    if (lid < getDocIdLimit()) {
        LidInfo li(0);
        {
            auto guard(_genHandler.takeGuard());
            li = vespalib::atomic::load_ref_acquire(_lidInfo.acquire_elem_ref(lid));
        }
        if (!li.empty() && li.valid()) {
            const FileChunk& fc(*_fileChunks[li.getFileId()]);
            sz = fc.read(lid, li.getChunkId(), buffer);
        }
    }
    return sz;
}

void LogDataStore::write(uint64_t serialNum, uint32_t lid, const void* buffer, size_t len) {
    std::unique_lock    guard(_updateLock);
    WriteableFileChunk& active = getActive(guard);
    write(std::move(guard), active, serialNum, lid, {buffer, len}, CpuCategory::WRITE);
}

void LogDataStore::write(MonitorGuard guard, FileId destinationFileId, uint32_t lid, ConstBufferRef data) {
    auto& destination = static_cast<WriteableFileChunk&>(*_fileChunks[destinationFileId.getId()]);
    write(std::move(guard), destination, destination.getSerialNum(), lid, data, CpuCategory::COMPACT);
}

void LogDataStore::write(MonitorGuard guard, WriteableFileChunk& destination, uint64_t serialNum, uint32_t lid,
                         ConstBufferRef data, CpuUsage::Category cpu_category) {
    LidInfo lm = destination.append(serialNum, lid, data, cpu_category);
    setLid(guard, lid, lm);
    if (destination.getFileId() == getActiveFileId(guard)) {
        requireSpace(std::move(guard), destination, cpu_category);
    }
}

void LogDataStore::requireSpace(MonitorGuard guard, WriteableFileChunk& active, CpuUsage::Category cpu_category) {
    CHECK(active.getFileId() == getActiveFileId(guard));
    size_t oldSz(active.getDiskFootprint());
    LOGF(spam, "Checking file {} size {} < {} AND #lids {} < {}", active.getName(), oldSz, _config.getMaxFileSize(),
         active.getNumLids(), _config.getMaxNumLids());
    if ((oldSz > _config.getMaxFileSize()) || (active.getNumLids() >= _config.getMaxNumLids())) {
        if (wait_for_prev_active(guard)) {
            return; // Active file chunk might have changed.
        }
        FileId fileId = allocateFileId(guard);
        setNewFileChunk(guard, createWritableFile(fileId, active.getSerialNum()));
        setActive(guard, fileId);
        std::unique_ptr<FileChunkHolder> activeHolder = holdFileChunk(guard, active.getFileId());
        guard.unlock();
        // Write chunks to old .dat file
        // Note: Feed latency spike
        active.flush(true, active.getSerialNum(), cpu_category);
        // Sync transaction log
        _tlSyncer.sync(active.getSerialNum());
        // sync old active .dat file, write pending chunks to old .idx file
        // and sync old .idx file to disk.
        active.flushPendingChunks(active.getSerialNum());
        active.freeze(cpu_category);
        on_freeze_prev_active();
        // TODO: Delay create of new file
        LOGF(debug, "Closed file {} of size {} and {} lids due to maxsize of {} or maxlids {} reached. Bloat is {}",
             active.getName(), active.getDiskFootprint(), active.getNumLids(), _config.getMaxFileSize(),
             _config.getMaxNumLids(), active.getDiskBloat());
    }
}

uint64_t LogDataStore::lastSyncToken() const {
    MonitorGuard guard(_updateLock);
    uint64_t     lastSerial(getActive(guard).getLastPersistedSerialNum());
    if (lastSerial == 0) {
        const FileChunk* prev = getPrevActive(guard);
        if (prev != nullptr) {
            lastSerial = prev->getLastPersistedSerialNum();
        }
        if (lastSerial == 0) {
            lastSerial = _frozen_prev_persisted_serial_num;
        }
    }
    return lastSerial;
}

uint64_t LogDataStore::tentativeLastSyncToken() const {
    MonitorGuard guard(_updateLock);
    return getActive(guard).getSerialNum();
}

vespalib::system_time LogDataStore::getLastFlushTime() const {
    if (lastSyncToken() == 0) {
        return {};
    }
    MonitorGuard          guard(_updateLock);
    vespalib::system_time timeStamp(getActive(guard).getModificationTime());
    if (timeStamp == vespalib::system_time()) {
        const FileChunk* prev = getPrevActive(guard);
        if (prev != nullptr) {
            timeStamp = prev->getModificationTime();
        }
        if (timeStamp == vespalib::system_time()) {
            timeStamp = _frozen_prev_modification_time;
        }
    }
    // TODO Needs to change when we decide on Flush time reference
    return timeStamp;
}

void LogDataStore::remove(uint64_t serialNum, uint32_t lid) {
    MonitorGuard guard(_updateLock);
    if (lid < getDocIdLimit()) {
        LidInfo lm = vespalib::atomic::load_ref_relaxed(_lidInfo[lid]);
        if (lm.valid()) {
            _fileChunks[lm.getFileId()]->remove(lid, lm.size());
        }
        lm = getActive(guard).append(serialNum, lid, {}, CpuCategory::WRITE);
        CHECK(lm.empty());
        vespalib::atomic::store_ref_release(_lidInfo[lid], lm);
    }
}

namespace {

std::string bloatMsg(size_t bloat, size_t usage) {
    return std::format("Disk bloat is now at {} of {} at {:.2f} percent", bloat, usage, (bloat * 100.0) / usage);
}

} // namespace

size_t LogDataStore::getMaxSpreadAsBloat() const {
    const size_t diskFootPrint = getDiskFootprint();
    const double maxSpread = getMaxBucketSpread();
    return (maxSpread > _config.getMaxBucketSpread()) ? diskFootPrint * (1.0 - 1.0 / maxSpread) : 0;
}

void LogDataStore::flush(uint64_t syncToken) {
    // Called by flush thread
    WriteableFileChunk*              active = nullptr;
    std::unique_ptr<FileChunkHolder> activeHolder;
    CHECK(syncToken == _initFlushSyncToken);
    {
        MonitorGuard guard(_updateLock);
        // Note: Feed latency spike
        // This is executed by an IFlushTarget,
        // but is a fundamental part of the WRITE pipeline of the data store.
        getActive(guard).flush(true, syncToken, CpuCategory::WRITE);
        active = &getActive(guard);
        activeHolder = holdFileChunk(guard, active->getFileId());
    }
    active->flushPendingChunks(syncToken);
    activeHolder.reset();
    LOGF(info, "Flushing. {}", bloatMsg(getDiskBloat(), getDiskFootprint()));
}

uint64_t LogDataStore::initFlush(uint64_t syncToken) {
    // Called by document db summary executor
    CHECK(syncToken >= _initFlushSyncToken);
    syncToken = flushActive(syncToken);
    _initFlushSyncToken = syncToken;
    return syncToken;
}

std::pair<bool, LogDataStore::FileId> LogDataStore::findNextToCompact(bool dueToBloat) {
    using CostMap = std::multimap<double, FileId, std::greater<double>>;
    CostMap      worst;
    MonitorGuard guard(_updateLock);
    for (size_t i(0); i < _fileChunks.size(); i++) {
        const auto& fc(_fileChunks[i]);
        if (fc && fc->frozen() && !_currentlyCompacting.contains(fc->getNameId())) {
            uint64_t usage = fc->getDiskFootprint();
            if (!dueToBloat && _bucketizer) {
                worst.emplace(fc->getBucketSpread(), FileId(i));
            } else if (dueToBloat && usage > 0) {
                double tmp(double(fc->getDiskBloat()) / usage);
                worst.emplace(tmp, FileId(i));
            }
        }
    }
    if (LOG_WOULD_LOG(debug)) {
        for (const auto& it : worst) {
            const FileChunk& fc = *_fileChunks[it.second.getId()];
            LOGF(debug,
                 "File '{}' has bloat '{:.2f}' and bucket-spread '{:.4f} numChunks={} , numBuckets={}, "
                 "numUniqueBuckets={}",
                 fc.getName(), it.first * 100, fc.getBucketSpread(), fc.getNumChunks(), fc.getNumBuckets(),
                 fc.getNumUniqueBuckets());
        }
    }
    std::pair<bool, FileId> retval(false, FileId(-1));
    if (!worst.empty()) {
        retval.first = true;
        retval.second = worst.begin()->second;
    }
    if (retval.first) {
        _currentlyCompacting.insert(_fileChunks[retval.second.getId()]->getNameId());
    }
    return retval;
}

void LogDataStore::compactWorst(uint64_t syncToken, bool compactDiskBloat) {
    uint64_t    usage = getDiskFootprint();
    uint64_t    bloat = getDiskBloat();
    const char* reason = compactDiskBloat ? "bloat" : "spread";
    LOGF(debug, "{}", bloatMsg(bloat, usage));
    const bool doCompact = (_fileChunks.size() > 1);
    if (doCompact) {
        LOGF(debug, "Will compact due to {}: {}", reason, bloatMsg(bloat, usage));
        auto worst = findNextToCompact(compactDiskBloat);
        if (worst.first) {
            compactFile(worst.second);
        }
        flushActiveAndWait(syncToken);
        usage = getDiskFootprint();
        bloat = getDiskBloat();
        LOGF(info, "Done compacting due to {}: {}", reason, bloatMsg(bloat, usage));
    } else {
        flushActiveAndWait(syncToken);
    }
}

SerialNum LogDataStore::flushFile(MonitorGuard guard, WriteableFileChunk& file, SerialNum syncToken,
                                  CpuUsage::Category cpu_category) {
    (void)guard;
    uint64_t lastSerial(file.getSerialNum());
    if (lastSerial > syncToken) {
        syncToken = lastSerial;
    }
    file.flush(false, syncToken, cpu_category);
    return syncToken;
}

void LogDataStore::flushFileAndWait(MonitorGuard guard, WriteableFileChunk& file, SerialNum syncToken) {
    // This function is always called in the context of compaction.
    syncToken = flushFile(std::move(guard), file, syncToken, CpuCategory::COMPACT);
    file.waitForDiskToCatchUpToNow();
    _tlSyncer.sync(syncToken);
    file.flushPendingChunks(syncToken);
}

SerialNum LogDataStore::flushActive(SerialNum syncToken) {
    MonitorGuard        guard(_updateLock);
    WriteableFileChunk& active = getActive(guard);
    // This is executed by an IFlushTarget (via initFlush),
    // but is a fundamental part of the WRITE pipeline of the data store.
    return flushFile(std::move(guard), active, syncToken, CpuCategory::WRITE);
}

void LogDataStore::flushActiveAndWait(SerialNum syncToken) {
    MonitorGuard        guard(_updateLock);
    WriteableFileChunk& active = getActive(guard);
    return flushFileAndWait(std::move(guard), active, syncToken);
}

bool LogDataStore::must_compact_to_the_active_file(const MonitorGuard& guard, NameId compacting_name_id,
                                                   size_t compactedSize) const {
    CHECK(hasUpdateLock(guard));
    auto next_id = compacting_name_id.next();
    auto next_next_id = next_id.next();
    auto it = _current_nameids.lower_bound(next_id);
    /*
     * If next_id or next_next_id is present among current files then the compaction must be to the active file.
     * The check for next_id is to avoid multiple files with same NameId, although this should never happen
     * due to eraseIncompleteCompactedFiles.
     * The check for next_next_id is needed to ensure correct result from findIncompleteCompactedFiles.
     */
    return ((it != _current_nameids.end() && !(next_next_id < *it)) ||
            (_config.getMinFileSizeFactor() * _config.getMaxFileSize() > compactedSize));
}

void LogDataStore::setNewFileChunk(const MonitorGuard& guard, FileChunk::UP file) {
    CHECK(hasUpdateLock(guard));
    size_t fileId = file->getFileId().getId();
    CHECK(!_fileChunks[fileId]);
    _fileChunks[fileId] = std::move(file);
    _current_nameids.emplace(_fileChunks[fileId]->getNameId());
}

void LogDataStore::compactFile(FileId fileId) {
    FileChunk::UP& fc(_fileChunks[fileId.getId()]);
    NameId         compactedNameId = fc->getNameId();
    LOGF(info, "Compacting file '{}' which has bloat '{:.2f}' and bucket-spread '{:.4f}", fc->getName(),
         100 * fc->getDiskBloat() / double(fc->getDiskFootprint()), fc->getBucketSpread());
    std::unique_ptr<IWriteData> compacter;
    FileId                      destinationFileId = FileId::active();
    if (_bucketizer) {
        MonitorGuard guard(_updateLock);
        size_t       disk_footprint = fc->getDiskFootprint();
        size_t       disk_bloat = fc->getDiskBloat();
        size_t       compacted_size = (disk_footprint <= disk_bloat) ? 0u : (disk_footprint - disk_bloat);
        if (!must_compact_to_the_active_file(guard, compactedNameId, compacted_size)) {
            destinationFileId = allocateFileId(guard);
            setNewFileChunk(guard, createWritableFile(destinationFileId, fc->getLastPersistedSerialNum(),
                                                      fc->getNameId().next()));
            auto& compact_to = dynamic_cast<WriteableFileChunk&>(*_fileChunks[destinationFileId.getId()]);
            compact_to.enable_flush_pending_chunks();
        }
        guard.unlock();
        size_t numSignificantBucketBits = computeNumberOfSignificantBucketIdBits(*_bucketizer, fc->getFileId());
        compacter = std::make_unique<BucketCompacter>(numSignificantBucketBits, _config.compactCompression(), *this,
                                                      _executor, *_bucketizer, fc->getFileId(), destinationFileId);
    } else {
        compacter = std::make_unique<docstore::Compacter>(*this);
    }

    fc->appendTo(_executor, *this, *compacter, fc->getNumChunks(), nullptr, CpuCategory::COMPACT);

    flushActiveAndWait(0);
    if (!destinationFileId.isActive()) {
        MonitorGuard guard(_updateLock);
        auto&        compactTo = dynamic_cast<WriteableFileChunk&>(*_fileChunks[destinationFileId.getId()]);
        flushFileAndWait(std::move(guard), compactTo, 0);
        compactTo.freeze(CpuCategory::COMPACT);
    }
    compacter.reset();

    std::this_thread::sleep_for(1s);
    Generation currentGeneration;
    {
        MonitorGuard guard(_updateLock);
        currentGeneration = _genHandler.getCurrentGeneration();
        _genHandler.incGeneration();
    }

    FileChunk::UP toDie;
    for (;;) {
        MonitorGuard guard(_updateLock);
        _genHandler.update_oldest_used_generation();
        if (currentGeneration < _genHandler.get_oldest_used_generation()) {
            if (canFileChunkBeDropped(guard, fc->getFileId())) {
                toDie = std::move(fc);
                break;
            }
        }
        guard.unlock();
        /*
         * Wait for requireSpace() and flush() methods to leave chunk
         * alone.
         */
        std::this_thread::sleep_for(1s);
    }
    toDie->erase();
    MonitorGuard guard(_updateLock);
    _currentlyCompacting.erase(compactedNameId);
    _current_nameids.erase(compactedNameId);
}

size_t LogDataStore::memoryUsed() const {
    size_t sz(memoryMeta());
    {
        MonitorGuard guard(_updateLock);
        for (const auto& fc : _fileChunks) {
            if (fc) {
                sz += fc->getMemoryFootprint();
            }
        }
    }
    return sz;
}

size_t LogDataStore::memoryMeta() const {
    MonitorGuard guard(_updateLock);
    size_t       sz(_lidInfo.getMemoryUsage().allocatedBytes());
    for (const auto& fc : _fileChunks) {
        if (fc) {
            sz += fc->getMemoryMetaFootprint();
        }
    }
    return sz;
}

FileChunk::FileId LogDataStore::allocateFileId(const MonitorGuard& guard) {
    CHECK(guard.owns_lock());
    for (size_t i(0); i < _fileChunks.size(); i++) {
        if (!_fileChunks[i]) {
            return FileId(i);
        }
    }
    // This assert is to verify that we have not gotten ourselves into a mess
    // that would require the use of locks to prevent. Just assure that the
    // below resize is 'safe'.
    CHECK(_fileChunks.capacity() > _fileChunks.size());
    _fileChunks.resize(_fileChunks.size() + 1);
    return FileId(_fileChunks.size() - 1);
}

size_t LogDataStore::getDiskFootprint() const {
    MonitorGuard guard(_updateLock);
    size_t       sz(0);
    for (const auto& fc : _fileChunks) {
        if (fc) {
            sz += fc->getDiskFootprint();
        }
    }
    return sz;
}

uint64_t LogDataStore::get_size_on_disk() const {
    MonitorGuard guard(_updateLock);
    uint64_t     sz(DiskSpaceCalculator::directory_placeholder_size());
    for (const auto& fc : _fileChunks) {
        if (fc) {
            sz += fc->get_size_on_disk();
        }
    }
    return sz;
}

size_t LogDataStore::getDiskHeaderFootprint() const {
    MonitorGuard guard(_updateLock);
    size_t       sz(0);
    for (const auto& fc : _fileChunks) {
        if (fc) {
            sz += fc->getDiskHeaderFootprint();
        }
    }
    return sz;
}

double LogDataStore::getMaxBucketSpread() const {
    double       maxSpread(1.0);
    MonitorGuard guard(_updateLock);
    for (FileId i(0); i < FileId(_fileChunks.size()); i = i.next()) {
        /// Ignore the the active file as it is never considered for reordering until completed and frozen.
        if (i != _active) {
            const auto& fc = _fileChunks[i.getId()];
            if (fc && _bucketizer && fc->frozen() && !_currentlyCompacting.contains(fc->getNameId())) {
                maxSpread = std::max(maxSpread, fc->getBucketSpread());
            }
        }
    }
    return maxSpread;
}

size_t LogDataStore::getDiskBloat() const {
    MonitorGuard guard(_updateLock);
    size_t       sz(0);
    for (FileId i(0); i < FileId(_fileChunks.size()); i = i.next()) {
        /// Do not count the holes in the last file as bloat as it is
        /// never considered for compaction until completed and frozen.
        if (i != _active) {
            const auto& chunk = _fileChunks[i.getId()];
            if (chunk && chunk->frozen() && !_currentlyCompacting.contains(chunk->getNameId())) {
                sz += chunk->getDiskBloat();
            }
        }
    }
    return sz;
}

std::string LogDataStore::createFileName(NameId id) const {
    return id.createName(getBaseDir());
}
std::string LogDataStore::createDatFileName(NameId id) const {
    return FileChunk::createDatFileName(id.createName(getBaseDir()));
}

std::string LogDataStore::createIdxFileName(NameId id) const {
    return FileChunk::createIdxFileName(id.createName(getBaseDir()));
}

FileChunk::UP LogDataStore::createReadOnlyFile(FileId fileId, NameId nameId) {
    auto file = std::make_unique<FileChunk>(fileId, nameId, getBaseDir(), _tune, _bucketizer.get());
    file->enableRead();
    return file;
}

FileChunk::UP LogDataStore::createWritableFile(FileId fileId, SerialNum serialNum, NameId nameId) {
    for (const auto& fc : _fileChunks) {
        if (fc && (fc->getNameId() == nameId)) {
            LOGF(error, "We already have a file registered with internal fileId={}, and external nameId={}",
                 fileId.getId(), nameId.getId());
            return {};
        }
    }
    uint32_t docIdLimit = (getDocIdLimit() != 0) ? getDocIdLimit() : std::numeric_limits<uint32_t>::max();
    auto     file =
        std::make_unique<WriteableFileChunk>(_executor, fileId, nameId, getBaseDir(), serialNum, docIdLimit,
                                             _config.getFileConfig(), _tune, _fileHeaderContext, _bucketizer.get());
    file->enableRead();
    return file;
}

FileChunk::UP LogDataStore::createWritableFile(FileId fileId, SerialNum serialNum) {
    return createWritableFile(fileId, serialNum, alloc_time_based_name_id());
}

namespace {

FileChunk::NameId name_id_from_time_point(vespalib::system_time time_point) {
    return FileChunk::NameId(time_point.time_since_epoch().count());
}

vespalib::system_time time_point_from_name_id(FileChunk::NameId name_id) {
    return vespalib::system_time(vespalib::system_clock::duration(name_id.getId()));
}

} // namespace

LogDataStore::NameId LogDataStore::alloc_time_based_name_id() {
    /*
     * name ids must be allocated with increasing values. They are normally based on the system clock,
     * thus system clock stepping backwards triggers special handling.
     */
    auto               now_time = vespalib::system_clock::now();
    auto               now_name_id = name_id_from_time_point(now_time);
    auto               allocated_name_id = now_name_id;
    auto               last_time = time_point_from_name_id(_last_name_id);
    auto               min_time = last_time + 1ms;
    constexpr uint64_t name_ids_for_compaction = 1000;
    auto               min_name_id =
        std::min(name_id_from_time_point(min_time), NameId(_last_name_id.getId() + name_ids_for_compaction));
    if (allocated_name_id < min_name_id && now_time + 1ms >= min_time) {
        // this should only happen during unit tests.
        std::this_thread::sleep_for(1ms);
        now_time = vespalib::system_clock::now();
        now_name_id = name_id_from_time_point(now_time);
        allocated_name_id = now_name_id;
    }
    if (allocated_name_id < min_name_id) {
        LOGF(warning,
             "LogDataStore::alloc_time_based_name_id(): Cannot use name id {}, last name id was {}, "
             "using min name id {}. System clock appears to have stepped backwards",
             now_name_id.getId(), _last_name_id.getId(), min_name_id.getId());
        allocated_name_id = min_name_id;
    }
    _last_name_id = allocated_name_id;
    return allocated_name_id;
}

namespace {

std::string lsSingleFile(const std::string& fileName) {
    fs::path path(fileName);
    return std::format("{}  {:20}  {:12}", fileName, vespalib::count_ns(fs::last_write_time(path).time_since_epoch()),
                       fs::file_size(path));
}

} // namespace

std::string LogDataStore::ls(const NameIdSet& partList) {
    std::string s;
    for (auto it(++partList.begin()), mt(partList.end()); it != mt; ++it) {
        s += lsSingleFile(createDatFileName(*it));
        s += "\n";
        s += lsSingleFile(createIdxFileName(*it));
    }
    return s;
}

static bool hasNonHeaderData(const std::string& name) {
    FastOS_File file(name.c_str());
    if (!file.OpenReadOnly()) {
        return false;
    }
    int64_t  fSize(file.getSize());
    uint32_t headerLen = 0;
    uint32_t minHeaderLen = vespalib::GenericHeader::getMinSize();
    if (fSize < minHeaderLen) {
        return false;
    }
    try {
        vespalib::FileHeader h;
        headerLen = h.readFile(file);
    } catch (vespalib::IllegalHeaderException& e) {
        file.SetPosition(0);
        try {
            vespalib::FileHeader::FileReader fr(file);
            uint32_t                         header2Len = vespalib::FileHeader::readSize(fr);
            if (header2Len <= fSize) {
                e.throwSelf(); // header not truncated
            }
        } catch (vespalib::IllegalHeaderException& e2) {
        }
        return false;
    }
    return fSize > headerLen;
}

void LogDataStore::verifyModificationTime(const NameIdSet& partList) {
    NameId              nameId(*partList.begin());
    std::string         datName(createDatFileName(nameId));
    std::string         idxName(createIdxFileName(nameId));
    vespalib::file_time prevDatTime = fs::last_write_time(fs::path(datName));
    vespalib::file_time prevIdxTime = fs::last_write_time(fs::path(idxName));
    for (auto it(++partList.begin()), mt(partList.end()); it != mt; ++it) {
        std::string prevDatNam(datName);
        std::string prevIdxNam(idxName);
        nameId = *it;
        datName = createDatFileName(nameId);
        idxName = createIdxFileName(nameId);
        vespalib::file_time      datTime = fs::last_write_time(fs::path(datName));
        vespalib::file_time      idxTime = fs::last_write_time(fs::path(idxName));
        ns_log::Logger::LogLevel logLevel = ns_log::Logger::debug;
        if ((datTime < prevDatTime) && hasNonHeaderData(datName)) {
            VLOG(logLevel, "Older file '%s' is newer (%s) than file '%s' (%s)\nDirectory =\n%s", prevDatNam.c_str(),
                 to_string(prevDatTime).c_str(), datName.c_str(), to_string(datTime).c_str(), ls(partList).c_str());
        }
        if ((idxTime < prevIdxTime) && hasNonHeaderData(idxName)) {
            VLOG(logLevel, "Older file '%s' is newer (%s) than file '%s' (%s)\nDirectory =\n%s", prevIdxNam.c_str(),
                 to_string(prevIdxTime).c_str(), idxName.c_str(), to_string(idxTime).c_str(), ls(partList).c_str());
        }
        prevDatTime = datTime;
        prevIdxTime = idxTime;
    }
}

void LogDataStore::preload() {
    // scan directory
    NameIdSet partList = scanDir(getBaseDir(), ".idx");
    NameIdSet datPartList = scanDir(getBaseDir(), ".dat");

    partList = eraseEmptyIdxFiles(std::move(partList));
    eraseDanglingDatFiles(partList, datPartList);
    partList = eraseIncompleteCompactedFiles(std::move(partList));

    if (!partList.empty()) {
        verifyModificationTime(partList);
        partList = scanDir(getBaseDir(), ".idx");
        for (auto it(partList.begin()), mt(--partList.end()); it != mt; it++) {
            _fileChunks.push_back(createReadOnlyFile(FileId(_fileChunks.size()), *it));
            _current_nameids.emplace(*it);
        }
        _fileChunks.push_back(isReadOnly() ? createReadOnlyFile(FileId(_fileChunks.size()), *partList.rbegin())
                                           : createWritableFile(FileId(_fileChunks.size()),
                                                                getMinLastPersistedSerialNum(), *partList.rbegin()));
        _last_name_id = *partList.rbegin();
        _current_nameids.emplace(*partList.rbegin());
    } else {
        if (!isReadOnly()) {
            _fileChunks.push_back(createWritableFile(FileId::first(), 0));
            _current_nameids.emplace(_fileChunks.back()->getNameId());
        } else {
            throw vespalib::IllegalArgumentException(
                getBaseDir() + " does not have any summary data... And that is no good in readonly case.");
        }
    }
    _active = FileId(_fileChunks.size() - 1);
    _prevActive = _active.prev();
}

uint32_t LogDataStore::getLastFileChunkDocIdLimit() {
    if (!_fileChunks.empty()) {
        return _fileChunks.back()->getDocIdLimit();
    }
    return std::numeric_limits<uint32_t>::max();
}

LogDataStore::NameIdSet LogDataStore::eraseEmptyIdxFiles(NameIdSet partList) {
    NameIdSet nonEmptyIdxPartList;
    for (const auto& part : partList) {
        std::string name(createFileName(part));
        if (FileChunk::isIdxFileEmpty(name)) {
            LOGF(warning, "We detected an empty idx file for part '{}'. Erasing it.", name);
            FileChunk::eraseIdxFile(name);
        } else {
            nonEmptyIdxPartList.insert(part);
        }
    }
    return nonEmptyIdxPartList;
}

LogDataStore::NameIdSet LogDataStore::findIncompleteCompactedFiles(const NameIdSet& partList) {
    NameIdSet incomplete;
    if (!partList.empty()) {
        auto it = partList.begin();
        for (FileChunk::NameId prev = *it++; it != partList.end(); it++) {
            if (prev.next() == *it) {
                if (!incomplete.empty() && (*incomplete.rbegin() == prev)) {
                    throw IllegalStateException(std::format("3 consecutive files {{{}, {}, {}}}. Impossible",
                                                            prev.getId() - 1, prev.getId(), it->getId()));
                }
                incomplete.insert(*it);
            }
            prev = *it;
        }
    }
    return incomplete;
}

LogDataStore::NameIdSet LogDataStore::getAllActiveFiles() const {
    MonitorGuard guard(_updateLock);
    return _current_nameids;
}

LogDataStore::NameIdSet LogDataStore::eraseIncompleteCompactedFiles(NameIdSet partList) {
    NameIdSet toRemove = findIncompleteCompactedFiles(partList);
    for (NameId toBeRemoved : toRemove) {
        partList.erase(toBeRemoved);
        std::string name(createFileName(toBeRemoved));
        LOGF(warning, "'{}' has been detected as an incompletely compacted file. Erasing it.", name);
        FileChunk::eraseIdxFile(name);
        FileChunk::eraseDatFile(name);
    }

    return partList;
}

void LogDataStore::eraseDanglingDatFiles(const NameIdSet& partList, const NameIdSet& datPartList) {
    auto   iib = partList.begin();
    auto   ii = iib;
    auto   iie = partList.end();
    auto   dib = datPartList.begin();
    auto   di = dib;
    auto   die = datPartList.end();
    auto   dirb = die;
    NameId endMarker(NameId::last());

    if (dirb != dib) {
        --dirb;
    }
    for (;;) {
        if (ii == iie && di == die) {
            break;
        }
        NameId ibase(ii == iie ? endMarker : *ii);
        NameId dbase(di == die ? endMarker : *di);
        if (ibase < dbase) {
            std::string name(createFileName(ibase));
            throw runtime_error(std::format("Missing file '{}.dat', found '{}.idx'", name, name));
        } else if (dbase < ibase) {
            std::string fileName = createFileName(dbase);
            LOGF(warning, "Removing dangling file '{}'", FileChunk::createDatFileName(fileName));
            FileChunk::eraseDatFile(fileName);
            ++di;
        } else {
            ++ii;
            ++di;
        }
    }
}

LogDataStore::NameIdSet LogDataStore::scanDir(const std::string& dir, const std::string& suffix) {
    NameIdSet                           baseFiles;
    std::filesystem::directory_iterator dir_scan{std::filesystem::path(dir)};
    for (auto& entry : dir_scan) {
        if (entry.is_regular_file()) {
            std::string file(entry.path().filename().string());
            if (file.size() > suffix.size() && file.find(suffix.c_str()) == file.size() - suffix.size()) {
                std::string base(file.substr(0, file.find(suffix.c_str())));
                char*       err(nullptr);
                errno = 0;
                NameId baseId(strtoul(base.c_str(), &err, 10));
                if ((errno == 0) && (err[0] == '\0')) {
                    std::string tmpFull = createFileName(baseId);
                    std::string tmp = tmpFull.substr(tmpFull.rfind('/') + 1);
                    CHECK(tmp == base);
                    baseFiles.insert(baseId);
                } else {
                    throw runtime_error(std::format(
                        "Error converting '{}' to a unsigned integer number. Error occurred at '{}'. Error is '{}'",
                        base, err, getLastErrorString()));
                }
            } else {
                LOGF(debug, "Skipping '{}' since it does not end with '{}'", file, suffix);
            }
        }
    }
    return baseFiles;
}

void LogDataStore::setLid(const MonitorGuard& guard, uint32_t lid, const LidInfo& meta) {
    (void)guard;
    if (lid < _lidInfo.size()) {
        _genHandler.update_oldest_used_generation();
        _lidInfo.reclaim_memory(_genHandler.get_oldest_used_generation());
        const LidInfo prev = vespalib::atomic::load_ref_relaxed(_lidInfo[lid]);
        if (prev.valid()) {
            _fileChunks[prev.getFileId()]->remove(lid, prev.size());
        }
    } else {
        _lidInfo.ensure_size(lid + 1, LidInfo());
        incGeneration();
    }
    updateDocIdLimit(lid + 1);
    vespalib::atomic::store_ref_release(_lidInfo[lid], meta);
}

void LogDataStore::incGeneration() {
    _lidInfo.setGeneration(_genHandler.getNextGeneration());
    _genHandler.incGeneration();
    _lidInfo.reclaim_memory(_genHandler.get_oldest_used_generation());
}

size_t LogDataStore::computeNumberOfSignificantBucketIdBits(const IBucketizer& bucketizer, FileId fileId) const {
    vespalib::BenchmarkTimer timer(1.0);
    size_t                   msbHistogram[64];
    memset(msbHistogram, 0, sizeof(msbHistogram));
    timer.before();
    auto bucketizerGuard = bucketizer.getGuard();
    auto lidGuard(_genHandler.takeGuard());
    for (size_t i(0), m(getDocIdLimit()); i < m; i++) {
        LidInfo lid(vespalib::atomic::load_ref_acquire(_lidInfo.acquire_elem_ref(i)));
        if (lid.valid() && (lid.getFileId() == fileId.getId())) {
            BucketId bucketId = bucketizer.getBucketOf(bucketizerGuard, i);
            size_t   msbCount = vespalib::Optimized::msbIdx(bucketId.toKey());
            msbHistogram[msbCount]++;
        }
    }
    timer.after();
    if (LOG_WOULD_LOG(debug)) {
        for (size_t i(0); i < 64; i++) {
            LOGF(info, "msbCount[{}] = {}", i, msbHistogram[i]);
        }
    }
    size_t msb(64);
    while ((msb > 0) && (msbHistogram[msb - 1] == 0)) {
        msb--;
    }
    LOGF(debug, "computeNumberOfSignificantBucketIdBits(file={}) = {} = {} took {:.3g} s", fileId.getId(), msb,
         msbHistogram[msb - 1], timer.min_time());
    return msb;
}

void LogDataStore::verify(bool reportOnly) const {
    MonitorGuard guard(_updateLock);
    for (const auto& fc : _fileChunks) {
        if (fc) {
            fc->verify(reportOnly);
        }
    }
}

class LogDataStore::WrapVisitor : public IWriteData {
    IDataStoreVisitor& _visitor;

public:
    void write(MonitorGuard guard, uint32_t chunkId, uint32_t lid, ConstBufferRef data) override {
        (void)chunkId;
        guard.unlock();
        _visitor.visit(lid, data.c_str(), data.size());
    }

    WrapVisitor(IDataStoreVisitor& visitor) : _visitor(visitor) {}
    void close() override {}
};

class LogDataStore::WrapVisitorProgress : public IFileChunkVisitorProgress {
    IDataStoreVisitorProgress& _progress;
    const uint32_t             _totalChunks;
    uint32_t                   _processedChunks;

public:
    void updateProgress() override {
        ++_processedChunks;
        if (_totalChunks != 0) {
            double progress =
                std::min(static_cast<double>(_processedChunks) / static_cast<double>(_totalChunks), 1.0);
            _progress.updateProgress(progress);
        }
    };

    WrapVisitorProgress(IDataStoreVisitorProgress& progress, uint32_t totalChunks)
        : _progress(progress), _totalChunks(totalChunks), _processedChunks(0u) {
        if (totalChunks == 0) {
            progress.updateProgress(1.0);
        }
    }
};

void LogDataStore::internalFlushAll() {
    uint64_t flushToken(initFlush(tentativeLastSyncToken()));
    _tlSyncer.sync(flushToken);
    flush(flushToken);
}

void LogDataStore::accept(IDataStoreVisitor& visitor, IDataStoreVisitorProgress& visitorProgress, bool prune) {
    WrapVisitor wrap(visitor);
    internalFlushAll();
    FileIdxVector fileChunks;
    fileChunks.reserve(_fileChunks.size());
    for (auto& fc : _fileChunks) {
        if (fc && (fc->getFileId() != _active)) {
            fileChunks.push_back(fc->getFileId());
        }
    }
    FileChunk& lfc = *_fileChunks[_active.getId()];

    uint32_t totalChunks = 0;
    for (auto& fc : fileChunks) {
        totalChunks += _fileChunks[fc.getId()]->getNumChunks();
    }
    uint32_t lastChunks = lfc.getNumChunks();
    totalChunks += lastChunks;
    WrapVisitorProgress wrapProgress(visitorProgress, totalChunks);
    for (FileId fcId : fileChunks) {
        FileChunk& fc = *_fileChunks[fcId.getId()];
        // accept() is used when reprocessing all documents stored (e.g. when adding attribute to a field).
        // We tag this work as WRITE, as the alternative to reprocessing would be to re-feed the data.
        fc.appendTo(_executor, *this, wrap, fc.getNumChunks(), &wrapProgress, CpuCategory::WRITE);
        if (prune) {
            internalFlushAll();
            FileChunk::UP toDie;
            {
                MonitorGuard guard(_updateLock);
                toDie = std::move(_fileChunks[fcId.getId()]);
            }
            toDie->erase();
            {
                MonitorGuard guard(_updateLock);
                _current_nameids.erase(toDie->getNameId());
            }
        }
    }
    lfc.appendTo(_executor, *this, wrap, lastChunks, &wrapProgress, CpuCategory::WRITE);
    if (prune) {
        internalFlushAll();
    }
}

double LogDataStore::getVisitCost() const {
    uint32_t     totalChunks = 0;
    MonitorGuard guard(_updateLock);
    for (const auto& fc : _fileChunks) {
        if (fc) {
            totalChunks += fc->getNumChunks();
        }
    }
    return totalChunks;
}

std::unique_ptr<LogDataStore::FileChunkHolder> LogDataStore::holdFileChunk(const MonitorGuard& guard, FileId fileId) {
    CHECK(guard.owns_lock());
    auto found = _holdFileChunks.find(fileId.getId());
    if (found == _holdFileChunks.end()) {
        _holdFileChunks[fileId.getId()] = 1;
    } else {
        CHECK(found->second < 2000u);
        found->second++;
    }
    return std::make_unique<FileChunkHolder>(*this, fileId);
}

void LogDataStore::unholdFileChunk(FileId fileId) {
    MonitorGuard guard(_updateLock);
    auto         found = _holdFileChunks.find(fileId.getId());
    CHECK(found != _holdFileChunks.end());
    CHECK(found->second > 0u);
    if (--found->second == 0u) {
        _holdFileChunks.erase(found);
    }
    // No signalling, compactWorst() sleeps and retries
}

bool LogDataStore::canFileChunkBeDropped(const MonitorGuard& guard, FileId fileId) const {
    CHECK(guard.owns_lock());
    return !_holdFileChunks.contains(fileId.getId());
}

DataStoreStorageStats LogDataStore::getStorageStats() const {
    uint64_t diskFootprint = getDiskFootprint();
    uint64_t size_on_disk = get_size_on_disk();
    uint64_t diskBloat = getDiskBloat();
    double   maxBucketSpread = getMaxBucketSpread();
    // Note: Naming consistency issue
    SerialNum lastSerialNum = tentativeLastSyncToken();
    SerialNum lastFlushedSerialNum = lastSyncToken();
    uint32_t  docIdLimit = getDocIdLimit();
    return DataStoreStorageStats(diskFootprint, size_on_disk, diskBloat, maxBucketSpread, lastSerialNum,
                                 lastFlushedSerialNum, docIdLimit);
}

vespalib::MemoryUsage LogDataStore::getMemoryUsage() const {
    MonitorGuard          guard(_updateLock);
    vespalib::MemoryUsage result;
    result.merge(_lidInfo.getMemoryUsage());
    for (const auto& fileChunk : _fileChunks) {
        if (fileChunk) {
            result.merge(fileChunk->getMemoryUsage());
        }
    }
    size_t extra_allocated = 0;
    extra_allocated += _fileChunks.capacity() * sizeof(FileChunkVector::value_type);
    extra_allocated += _holdFileChunks.capacity() * sizeof(uint32_t);
    size_t extra_used = 0;
    extra_used += _fileChunks.size() * sizeof(FileChunkVector::value_type);
    extra_used += _holdFileChunks.size() * sizeof(uint32_t);
    result.incAllocatedBytes(extra_allocated);
    result.incUsedBytes(extra_used);
    return result;
}

std::vector<DataStoreFileChunkStats> LogDataStore::getFileChunkStats() const {
    std::vector<DataStoreFileChunkStats> result;
    {
        MonitorGuard guard(_updateLock);
        for (const auto& fc : _fileChunks) {
            if (fc) {
                result.push_back(fc->getStats());
            }
        }
    }
    std::sort(result.begin(), result.end());
    return result;
}

size_t LogDataStore::max_file_size() const noexcept {
    return _config.getMaxFileSize();
}

void LogDataStore::compactLidSpace(uint32_t wantedDocLidLimit) {
    MonitorGuard guard(_updateLock);
    CHECK(wantedDocLidLimit <= getDocIdLimit());
    for (size_t i = wantedDocLidLimit; i < _lidInfo.size(); ++i) {
        vespalib::atomic::store_ref_release(_lidInfo[i], LidInfo());
    }
    setDocIdLimit(wantedDocLidLimit);
    _compactLidSpaceGeneration = _genHandler.getCurrentGeneration();
    incGeneration();
}

bool LogDataStore::canShrinkLidSpace() const {
    MonitorGuard guard(_updateLock);
    return canShrinkLidSpace(guard);
}

bool LogDataStore::canShrinkLidSpace(const MonitorGuard&) const {
    // Update lock is held, allowing call to _lidInfo.get_size()
    return getDocIdLimit() < _lidInfo.get_size() &&
           _compactLidSpaceGeneration < _genHandler.get_oldest_used_generation();
}

size_t LogDataStore::getEstimatedShrinkLidSpaceGain() const {
    MonitorGuard guard(_updateLock);
    if (!canShrinkLidSpace(guard)) {
        return 0;
    }
    // Update lock is held, allowing call to _lidInfo.get_size()
    return (_lidInfo.get_size() - getDocIdLimit()) * sizeof(uint64_t);
}

void LogDataStore::shrinkLidSpace() {
    MonitorGuard guard(_updateLock);
    if (!canShrinkLidSpace(guard)) {
        return;
    }
    _lidInfo.shrink(getDocIdLimit());
    incGeneration();
}

FileChunk::FileId LogDataStore::getActiveFileId(const MonitorGuard& guard) const {
    CHECK(hasUpdateLock(guard));
    (void)guard;
    return _active;
}

WriteableFileChunk& LogDataStore::getActive(const MonitorGuard& guard) {
    CHECK(hasUpdateLock(guard));
    return static_cast<WriteableFileChunk&>(*_fileChunks[_active.getId()]);
}

const WriteableFileChunk& LogDataStore::getActive(const MonitorGuard& guard) const {
    CHECK(hasUpdateLock(guard));
    return static_cast<const WriteableFileChunk&>(*_fileChunks[_active.getId()]);
}

const FileChunk* LogDataStore::getPrevActive(const MonitorGuard& guard) const {
    CHECK(hasUpdateLock(guard));
    return (!_prevActive.isActive()) ? _fileChunks[_prevActive.getId()].get() : nullptr;
}
void LogDataStore::setActive(const MonitorGuard& guard, FileId fileId) {
    CHECK(hasUpdateLock(guard));
    _prevActive = _active;
    _active = fileId;
}

} // namespace search
