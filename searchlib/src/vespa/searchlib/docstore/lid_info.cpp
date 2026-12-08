// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "lid_info.h"

#include <format>
#include <stdexcept>

namespace search {

LidInfo::LidInfo(uint32_t fileId, uint32_t chunkId, uint32_t sz) {
    if (fileId >= getFileIdLimit()) {
        throw std::runtime_error(
            std::format("LidInfo(fileId={}, chunkId={}, size={}) has invalid fileId larger than {}", fileId, chunkId,
                        sz, getFileIdLimit() - 1));
    }
    if (chunkId >= getChunkIdLimit()) {
        throw std::runtime_error(
            std::format("LidInfo(fileId={}, chunkId={}, size={}) has invalid chunkId larger than {}", fileId, chunkId,
                        sz, getChunkIdLimit() - 1));
    }
    if (sz >= getSizeLimit()) {
        throw std::runtime_error(
            std::format("LidInfo(fileId={}, chunkId={}, size={}) has too large size larger than {}", fileId, chunkId,
                        sz, getSizeLimit() - 1));
    }
    _value.v.fileId = fileId;
    _value.v.chunkId = chunkId;
    _value.v.size = computeAlignedSize(sz);
}

} // namespace search
