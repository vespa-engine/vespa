// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "hash_map_key_policy.h"

#include <vespa/vespalib/util/generationholder.h>

#include <atomic>
#include <functional>
#include <memory>
#include <utility>

namespace vespalib {
class MemoryUsage;
}
namespace vespalib::datastore {

class EntryRefFilter;
struct ICompactable;
template <typename KeyPolicy> class FixedSizeHashMapT;

/*
 * Hash map, meant to support a faster dictionary with relation to lookups.
 *
 * The key type is given by the key policy. Either the key references
 * an entry in a UniqueStore (EntryRefHashKeyPolicy) or it is a plain
 * uint32_t (U32HashKeyPolicy). The value references a posting list
 * (cf. search::attribute::PostingStore).
 *
 * The map is split into a few shards, each a FixedSizeHashMapT. A shard
 * that is full is replaced by a bigger copy, while the old copy is held
 * until no reader can access it.
 *
 * This structure supports one writer and many readers.
 *
 * A reader must own an appropriate GenerationGuard to ensure
 * that memory is held while it can be accessed by reader.
 *
 * The writer must update generation and call assign_generation and
 * reclaim_memory as needed to free up memory no longer needed by any
 * readers.
 */
template <typename KeyPolicy> class ShardedHashMapT {
public:
    using FixedMap = FixedSizeHashMapT<KeyPolicy>;
    using Key = typename KeyPolicy::Key;
    using HashContext = typename KeyPolicy::HashContext;
    using KvType = std::pair<typename KeyPolicy::AtomicKey, AtomicEntryRef>;
    static constexpr bool key_refs_data_store = KeyPolicy::key_refs_data_store;

private:
    GenerationHolder                   _gen_holder;
    static constexpr size_t            num_shards = 3;
    std::atomic<FixedMap*>             _maps[num_shards];
    std::unique_ptr<const HashContext> _comp;

    void alloc_shard(size_t shard_idx);
    void hold_shard(std::unique_ptr<const FixedMap> map);

public:
    explicit ShardedHashMapT(std::unique_ptr<const HashContext> comp);
    ShardedHashMapT()
        requires(!key_refs_data_store);
    ~ShardedHashMapT();
    KvType& add(const HashContext& comp, Key key, std::function<Key()>& insert_entry);
    KvType* remove(const HashContext& comp, Key key);
    KvType* find(const HashContext& comp, Key key);
    const KvType* find(const HashContext& comp, Key key) const;
    /*
     * Convenience functions for plain keys, where no hash context is needed.
     */
    KvType& add(Key key)
        requires(!key_refs_data_store);
    KvType* remove(Key key)
        requires(!key_refs_data_store)
    {
        return remove(*_comp, key);
    }
    KvType* find(Key key)
        requires(!key_refs_data_store)
    {
        return find(*_comp, key);
    }
    const KvType* find(Key key) const
        requires(!key_refs_data_store)
    {
        return find(*_comp, key);
    }
    void assign_generation(Generation current_gen);
    void reclaim_memory(Generation oldest_used_gen);
    size_t size() const noexcept;
    const HashContext& get_default_comparator() const noexcept { return *_comp; }
    MemoryUsage get_memory_usage() const;
    void foreach_key(std::function<void(Key)> callback) const;
    // Call callback for each (key, value) entry. Only for the writer.
    void foreach_kv(std::function<void(Key, EntryRef)> callback) const;
    void move_keys_on_compact(ICompactable& compactable, const EntryRefFilter& compacting_buffers)
        requires key_refs_data_store;
    bool normalize_values(std::function<EntryRef(EntryRef)> normalize);
    bool normalize_values(std::function<void(std::vector<EntryRef>&)> normalize, const EntryRefFilter& filter);
    void foreach_value(std::function<void(const std::vector<EntryRef>&)> callback, const EntryRefFilter& filter);
    bool has_held_buffers() const;
    void compact_worst_shard();
};

using ShardedHashMap = ShardedHashMapT<EntryRefHashKeyPolicy>;
using U32ShardedHashMap = ShardedHashMapT<U32HashKeyPolicy>;

extern template class ShardedHashMapT<EntryRefHashKeyPolicy>;
extern template class ShardedHashMapT<U32HashKeyPolicy>;

} // namespace vespalib::datastore
