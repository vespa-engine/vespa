// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <cstddef>
#include <cstdint>

namespace search::tensor {

/**
 * Prefetch every cache line spanned by [buf, buf + num_bytes), exactly once.
 *
 * The buffer is not necessarily cache line aligned, so we start from the cache line
 * containing buf. This also covers the tail when it ends up in an extra cache line.
 */
inline void prefetch_buffer(const void* buf, size_t num_bytes) noexcept {
    constexpr uintptr_t cache_line_size = 64;
    const auto          begin = reinterpret_cast<uintptr_t>(buf);
    const auto          end = begin + num_bytes;
    for (uintptr_t line = begin & ~(cache_line_size - 1); line < end; line += cache_line_size) {
        __builtin_prefetch(reinterpret_cast<const void*>(line));
    }
}

} // namespace search::tensor
