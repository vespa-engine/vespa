// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "translogserverapp.h"

#include <vespa/check_require.h>
#include <vespa/config/subscription/configuri.h>
#include <vespa/vespalib/util/time.h>

#include <vespa/config/helper/configfetcher.hpp>

#include <vespa/log/logf.h>
LOG_SETUP(".translogserverapp");

using search::common::FileHeaderContext;

namespace search::transactionlog {

TransLogServerApp::TransLogServerApp(const config::ConfigUri& tlsConfigUri,
                                     const FileHeaderContext& fileHeaderContext)
    : _lock(),
      _tls(),
      _tlsConfig(),
      _tlsConfigFetcher(std::make_unique<config::ConfigFetcher>(tlsConfigUri.getContext())),
      _fileHeaderContext(fileHeaderContext) {
    _tlsConfigFetcher->subscribe<searchlib::TranslogserverConfig>(tlsConfigUri.getConfigId(), this);
    _tlsConfigFetcher->start();
}

namespace {

Encoding::Crc getCrc(searchlib::TranslogserverConfig::Crcmethod crcType) {
    switch (crcType) {
    case searchlib::TranslogserverConfig::Crcmethod::ccitt_crc32:
        return Encoding::Crc::ccitt_crc32;
    case searchlib::TranslogserverConfig::Crcmethod::xxh64:
        return Encoding::Crc::xxh64;
    }
    CHECK(false);
}

Encoding::Compression getCompression(searchlib::TranslogserverConfig::Compression::Type type) {
    switch (type) {
    case searchlib::TranslogserverConfig::Compression::Type::NONE:
    case searchlib::TranslogserverConfig::Compression::Type::NONE_MULTI:
        return Encoding::Compression::none_multi;
    case searchlib::TranslogserverConfig::Compression::Type::LZ4:
        return Encoding::Compression::lz4;
    case searchlib::TranslogserverConfig::Compression::Type::ZSTD:
        return Encoding::Compression::zstd;
    }
    CHECK(false);
}

Encoding getEncoding(const searchlib::TranslogserverConfig& cfg) {
    return Encoding(getCrc(cfg.crcmethod), getCompression(cfg.compression.type));
}

DomainConfig getDomainConfig(const searchlib::TranslogserverConfig& cfg) {
    DomainConfig dcfg;
    dcfg.setEncoding(getEncoding(cfg))
        .setCompressionLevel(cfg.compression.level)
        .setPartSizeLimit(cfg.filesizemax)
        .setChunkSizeLimit(cfg.chunk.sizelimit)
        .setFSyncOnCommit(cfg.usefsync);
    return dcfg;
}

void logReconfig(const searchlib::TranslogserverConfig& cfg, const DomainConfig& dcfg) {
    LOGF(config,
         "configure Transaction Log Server {} at port {}\n"
         "DomainConfig {{encoding={{{}, {}}}, compression_level={}, part_limit={}, chunk_limit={}}}",
         cfg.servername, cfg.listenport, static_cast<int>(dcfg.getEncoding().getCrc()),
         static_cast<int>(dcfg.getEncoding().getCompression()), dcfg.getCompressionlevel(), dcfg.getPartSizeLimit(),
         dcfg.getChunkSizeLimit());
}

size_t derive_num_threads(uint32_t configured_cores, uint32_t actual_cores) {
    return (configured_cores > 0) ? configured_cores : std::max(1u, std::min(4u, actual_cores / 8));
}

} // namespace

void TransLogServerApp::start(FNET_Transport& transport, uint32_t num_cores) {
    std::lock_guard<std::mutex> guard(_lock);
    auto                        c = _tlsConfig.get();
    DomainConfig                domainConfig = getDomainConfig(*c);
    logReconfig(*c, domainConfig);
    _tls = std::make_shared<TransLogServer>(transport, c->servername, c->listenport, c->basedir, _fileHeaderContext,
                                            domainConfig, derive_num_threads(c->maxthreads, num_cores));
}

TransLogServerApp::~TransLogServerApp() {
    _tlsConfigFetcher->close();
}

void TransLogServerApp::configure(std::unique_ptr<searchlib::TranslogserverConfig> cfg) {

    std::lock_guard<std::mutex> guard(_lock);
    DomainConfig                dcfg = getDomainConfig(*cfg);
    logReconfig(*cfg, dcfg);
    _tlsConfig.set(cfg.release());
    _tlsConfig.latch();
    if (_tls) {
        _tls->setDomainConfig(dcfg);
    }
}

TransLogServer::SP TransLogServerApp::getTransLogServer() const {
    std::lock_guard<std::mutex> guard(_lock);
    return _tls;
}

} // namespace search::transactionlog
