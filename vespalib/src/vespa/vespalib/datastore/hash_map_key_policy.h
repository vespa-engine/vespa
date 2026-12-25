// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "atomic_entry_ref.h"
#include "atomic_value_wrapper.h"

#include <cstdint>

namespace vespalib::datastore {

class EntryComparator;
class ShardedHashComparator;

/*
 * Key policies for FixedSizeHashMapT and ShardedHashMapT.
 *
 * A key policy gives the key type, an atomic wrapper for it, the hash
 * context passed to the hash map, and the comparator used to find the
 * shard and hash chain for a key and to compare keys.
 */

/*
 * Key policy for hash maps where the key references an entry in a
 * data store (e.g. a UniqueStore). Hashing and equality go through
 * an EntryComparator that looks at the referenced values.
 */
struct EntryRefHashKeyPolicy {
    using Key = EntryRef;
    using AtomicKey = AtomicEntryRef;
    using HashContext = EntryComparator;
    using Comparator = ShardedHashComparator;
    static constexpr bool key_refs_data_store = true;
    static bool is_valid(Key key) noexcept { return key.valid(); }
};

/*
 * Hash context for hash maps with plain uint32_t keys. Stateless, since
 * the key itself is the value.
 */
struct U32HashContext {};

class U32ShardedHashComparator {
public:
    U32ShardedHashComparator(const U32HashContext&, uint32_t key, uint32_t num_shards) noexcept : _key(key) {
        // Fibonacci hashing, to spread keys that are dense or have
        // a common bias over both shards and hash chains.
        uint32_t hash = static_cast<uint32_t>((uint64_t(key) * 0x9e3779b97f4a7c15ull) >> 32);
        _shard_idx = hash % num_shards;
        _hash_idx = hash / num_shards;
    }
    uint32_t hash_idx() const noexcept { return _hash_idx; }
    uint32_t shard_idx() const noexcept { return _shard_idx; }
    bool equal(uint32_t rhs) const noexcept { return _key == rhs; }

private:
    uint32_t _key;
    uint32_t _shard_idx;
    uint32_t _hash_idx;
};

/*
 * Key policy for hash maps with plain uint32_t keys. All key values are valid.
 *
 * The key is written before a node is published to readers, a removed
 * node is only reused after its generation has been reclaimed, and unlike
 * EntryRef keys it is never moved on compaction. The key thus never changes
 * while visible to readers, so the atomic wrapper is likely unnecessary and
 * could be replaced by a plain uint32_t.
 */
struct U32HashKeyPolicy {
    using Key = uint32_t;
    using AtomicKey = AtomicValueWrapper<uint32_t>;
    using HashContext = U32HashContext;
    using Comparator = U32ShardedHashComparator;
    static constexpr bool key_refs_data_store = false;
    static bool is_valid(Key) noexcept { return true; }
};

} // namespace vespalib::datastore
