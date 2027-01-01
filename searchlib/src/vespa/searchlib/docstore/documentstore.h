// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "idocumentstore.h"

#include <vespa/vespalib/util/compressionconfig.h>

namespace search::docstore {
class VisitCache;
class BackingStore;
class Cache;
} // namespace search::docstore

namespace search {

/**
 * Simple document store that contains serialized Document instances.
 * updates will be held in memory until flush() is called.
 * Uses a Local ID as key.
 **/
class DocumentStore : public IDocumentStore {
public:
    class Config {
    public:
        enum UpdateStrategy { INVALIDATE, UPDATE };
        using CompressionConfig = vespalib::compression::CompressionConfig;
        Config() noexcept
            : _compression(CompressionConfig::LZ4, 9, 70), _maxCacheBytes(1000000000), _updateStrategy(INVALIDATE) {}
        Config(CompressionConfig compression, size_t maxCacheBytes) noexcept
            : _compression((maxCacheBytes != 0) ? compression : CompressionConfig::NONE),
              _maxCacheBytes(maxCacheBytes),
              _updateStrategy(INVALIDATE) {}
        CompressionConfig getCompression() const { return _compression; }
        size_t getMaxCacheBytes() const { return _maxCacheBytes; }
        Config& disableCache() {
            _maxCacheBytes = 0;
            return *this;
        }
        Config& updateStrategy(UpdateStrategy strategy) {
            _updateStrategy = strategy;
            return *this;
        }
        UpdateStrategy updateStrategy() const { return _updateStrategy; }
        bool operator==(const Config&) const;

    private:
        CompressionConfig _compression;
        size_t            _maxCacheBytes;
        UpdateStrategy    _updateStrategy;
    };

    /**
     * Construct a document store.
     * If the "simpledocstore.dat" data file exists, reads meta-data (offsets) into memory.
     *
     * @throws vespalib::IoException if the file is corrupt or other IO problems occur.
     * @param baseDir  The path to a directory where "simpledocstore.dat" will exist.
     **/
    DocumentStore(const Config& config, IDataStore& store);
    ~DocumentStore() override;

    DocumentUP read(DocumentIdT lid, const document::DocumentTypeRepo& repo, bool allowCache = true) const override;
    void prefetch(const LidVector& lids) const override;
    void visit(const LidVector& lids, const document::DocumentTypeRepo& repo,
               IDocumentVisitor& visitor) const override;
    void write(uint64_t synkToken, DocumentIdT lid, const document::Document& doc) override;
    void write(uint64_t synkToken, DocumentIdT lid, const vespalib::nbostream& os) override;
    void remove(uint64_t syncToken, DocumentIdT lid) override;
    void move(uint64_t syncToken, DocumentIdT fromLid, DocumentIdT toLid, const document::Document& doc) override;
    void flush(uint64_t syncToken) override;
    uint64_t initFlush(uint64_t synctoken) override;
    void compactBloat(uint64_t syncToken) override;
    void compactSpread(uint64_t syncToken) override;
    uint64_t lastSyncToken() const override;
    uint64_t tentativeLastSyncToken() const override;
    vespalib::system_time getLastFlushTime() const override;
    uint32_t getDocIdLimit() const override { return _backingStore.getDocIdLimit(); }
    size_t memoryUsed() const override { return _backingStore.memoryUsed(); }
    size_t getDiskFootprint() const override { return _backingStore.getDiskFootprint(); }
    uint64_t get_size_on_disk() const override { return _backingStore.get_size_on_disk(); }
    size_t getDiskBloat() const override { return _backingStore.getDiskBloat(); }
    size_t getMaxSpreadAsBloat() const override { return _backingStore.getMaxSpreadAsBloat(); }
    vespalib::CacheStats getCacheStats() const override;
    size_t memoryMeta() const override { return _backingStore.memoryMeta(); }
    const std::string& getBaseDir() const override { return _backingStore.getBaseDir(); }
    void accept(IDocumentStoreReadVisitor& visitor, IDocumentStoreVisitorProgress& visitorProgress,
                const document::DocumentTypeRepo& repo) override;
    void accept(IDocumentStoreRewriteVisitor& visitor, IDocumentStoreVisitorProgress& visitorProgress,
                const document::DocumentTypeRepo& repo) override;
    double getVisitCost() const override;
    DataStoreStorageStats getStorageStats() const override;
    vespalib::MemoryUsage getMemoryUsage() const override;
    std::vector<DataStoreFileChunkStats> getFileChunkStats() const override;
    [[nodiscard]] size_t max_file_size() const noexcept override;
    size_t getCacheCapacity() const;

    /**
     * Implements common::ICompactableLidSpace
     */
    void compactLidSpace(uint32_t wantedDocLidLimit) override;
    bool canShrinkLidSpace() const override;
    size_t getEstimatedShrinkLidSpaceGain() const override;
    void shrinkLidSpace() override;
    void reconfigure(const Config& config);

private:
    bool useCache() const;
    Config::UpdateStrategy updateStrategy() const;
    enum class CacheOp { WRITE, UPDATE };
    void writeThroughCache(uint64_t syncToken, DocumentIdT lid, const vespalib::nbostream& stream, CacheOp cacheOp);

    template <class> class WrapVisitor;
    class WrapVisitorProgress;
    IDataStore&                             _backingStore;
    std::unique_ptr<docstore::BackingStore> _store;
    std::unique_ptr<docstore::Cache>        _cache;
    std::unique_ptr<docstore::VisitCache>   _visitCache;
    std::atomic<Config::UpdateStrategy>     _updateStrategy;
    mutable std::atomic<uint64_t>           _uncached_lookups;
};

} // namespace search
