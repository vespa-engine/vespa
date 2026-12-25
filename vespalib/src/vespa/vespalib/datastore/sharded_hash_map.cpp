// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "sharded_hash_map.h"

#include "entry_comparator.h"
#include "fixed_size_hash_map.h"

#include <vespa/vespalib/util/memoryusage.h>

#include <type_traits>

namespace vespalib::datastore {

static_assert(std::is_same_v<ShardedHashMapT<EntryRefHashKeyPolicy>::KvType, FixedSizeHashMap::KvType>);
static_assert(std::is_same_v<ShardedHashMapT<U32HashKeyPolicy>::KvType, U32FixedSizeHashMap::KvType>);

template <typename FixedMap> class ShardedHashMapShardHeld : public GenerationHeldBase {
    std::unique_ptr<const FixedMap> _data;

public:
    ShardedHashMapShardHeld(size_t size, std::unique_ptr<const FixedMap> data);
    ~ShardedHashMapShardHeld() override;
};

template <typename FixedMap>
ShardedHashMapShardHeld<FixedMap>::ShardedHashMapShardHeld(size_t size, std::unique_ptr<const FixedMap> data)
    : GenerationHeldBase(size), _data(std::move(data)) {
}

template <typename FixedMap> ShardedHashMapShardHeld<FixedMap>::~ShardedHashMapShardHeld() = default;

template <typename KeyPolicy>
ShardedHashMapT<KeyPolicy>::ShardedHashMapT(std::unique_ptr<const HashContext> comp)
    : _gen_holder(), _maps(), _comp(std::move(comp)) {
}

template <typename KeyPolicy>
ShardedHashMapT<KeyPolicy>::ShardedHashMapT()
    requires(!key_refs_data_store)
    : ShardedHashMapT(std::make_unique<const HashContext>()) {
}

template <typename KeyPolicy>
ShardedHashMapT<KeyPolicy>::~ShardedHashMapT() {
    _gen_holder.reclaim_all();
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_relaxed);
        delete map;
    }
}

template <typename KeyPolicy>
void ShardedHashMapT<KeyPolicy>::alloc_shard(size_t shard_idx) {
    auto map = _maps[shard_idx].load(std::memory_order_relaxed);
    if (map == nullptr) {
        auto umap = std::make_unique<FixedMap>(2u, 3u, num_shards);
        _maps[shard_idx].store(umap.release(), std::memory_order_release);
    } else {
        auto umap = std::make_unique<FixedMap>(map->size() * 2 + 2, map->size() * 3 + 3, num_shards, *map, *_comp);
        _maps[shard_idx].store(umap.release(), std::memory_order_release);
        hold_shard(std::unique_ptr<const FixedMap>(map));
    }
}

template <typename KeyPolicy>
void ShardedHashMapT<KeyPolicy>::hold_shard(std::unique_ptr<const FixedMap> map) {
    auto usage = map->get_memory_usage();
    auto hold = std::make_unique<ShardedHashMapShardHeld<FixedMap>>(usage.allocatedBytes(), std::move(map));
    _gen_holder.insert(std::move(hold));
}

template <typename KeyPolicy>
typename ShardedHashMapT<KeyPolicy>::KvType& ShardedHashMapT<KeyPolicy>::add(const HashContext& comp, Key key_ref,
                                                                             std::function<Key()>& insert_entry) {
    typename KeyPolicy::Comparator shardedComp(comp, key_ref, num_shards);
    auto                           map = _maps[shardedComp.shard_idx()].load(std::memory_order_relaxed);
    if (map == nullptr || map->full()) {
        alloc_shard(shardedComp.shard_idx());
        map = _maps[shardedComp.shard_idx()].load(std::memory_order_relaxed);
    }
    return map->add(shardedComp, insert_entry);
}

template <typename KeyPolicy>
typename ShardedHashMapT<KeyPolicy>::KvType& ShardedHashMapT<KeyPolicy>::add(Key key)
    requires(!key_refs_data_store)
{
    std::function<Key()> insert_entry([key]() noexcept -> Key { return key; });
    return add(*_comp, key, insert_entry);
}

template <typename KeyPolicy>
typename ShardedHashMapT<KeyPolicy>::KvType* ShardedHashMapT<KeyPolicy>::remove(const HashContext& comp,
                                                                                Key                key_ref) {
    typename KeyPolicy::Comparator shardedComp(comp, key_ref, num_shards);
    auto                           map = _maps[shardedComp.shard_idx()].load(std::memory_order_relaxed);
    if (map == nullptr) {
        return nullptr;
    }
    return map->remove(shardedComp);
}

template <typename KeyPolicy>
typename ShardedHashMapT<KeyPolicy>::KvType* ShardedHashMapT<KeyPolicy>::find(const HashContext& comp, Key key_ref) {
    typename KeyPolicy::Comparator shardedComp(comp, key_ref, num_shards);
    auto                           map = _maps[shardedComp.shard_idx()].load(std::memory_order_acquire);
    if (map == nullptr) {
        return nullptr;
    }
    return map->find(shardedComp);
}

template <typename KeyPolicy>
const typename ShardedHashMapT<KeyPolicy>::KvType* ShardedHashMapT<KeyPolicy>::find(const HashContext& comp,
                                                                                    Key key_ref) const {
    typename KeyPolicy::Comparator shardedComp(comp, key_ref, num_shards);
    auto                           map = _maps[shardedComp.shard_idx()].load(std::memory_order_acquire);
    if (map == nullptr) {
        return nullptr;
    }
    return map->find(shardedComp);
}

template <typename KeyPolicy>
void ShardedHashMapT<KeyPolicy>::assign_generation(Generation current_gen) {
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_relaxed);
        if (map != nullptr) {
            map->assign_generation(current_gen);
        }
    }
    _gen_holder.assign_generation(current_gen);
}

template <typename KeyPolicy>
void ShardedHashMapT<KeyPolicy>::reclaim_memory(Generation oldest_used_gen) {
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_relaxed);
        if (map != nullptr) {
            map->reclaim_memory(oldest_used_gen);
        }
    }
    _gen_holder.reclaim(oldest_used_gen);
}

template <typename KeyPolicy>
size_t ShardedHashMapT<KeyPolicy>::size() const noexcept {
    size_t result = 0;
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_acquire);
        if (map != nullptr) {
            result += map->size();
        }
    }
    return result;
}

template <typename KeyPolicy>
MemoryUsage ShardedHashMapT<KeyPolicy>::get_memory_usage() const {
    MemoryUsage memory_usage(sizeof(ShardedHashMapT), sizeof(ShardedHashMapT), 0, 0);
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_acquire);
        if (map != nullptr) {
            memory_usage.merge(map->get_memory_usage());
        }
    }
    size_t gen_holder_held_bytes = _gen_holder.get_held_bytes();
    memory_usage.incAllocatedBytes(gen_holder_held_bytes);
    memory_usage.incAllocatedBytesOnHold(gen_holder_held_bytes);
    return memory_usage;
}

template <typename KeyPolicy>
void ShardedHashMapT<KeyPolicy>::foreach_key(std::function<void(Key)> callback) const {
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_acquire);
        if (map != nullptr) {
            map->foreach_key(callback);
        }
    }
}

template <typename KeyPolicy>
void ShardedHashMapT<KeyPolicy>::foreach_kv(std::function<void(Key, EntryRef)> callback) const {
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_relaxed);
        if (map != nullptr) {
            map->foreach_kv(callback);
        }
    }
}

template <typename KeyPolicy>
void ShardedHashMapT<KeyPolicy>::move_keys_on_compact(ICompactable&         compactable,
                                                      const EntryRefFilter& compacting_buffers)
    requires key_refs_data_store
{
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_relaxed);
        if (map != nullptr) {
            map->move_keys_on_compact(compactable, compacting_buffers);
        }
    }
}

template <typename KeyPolicy>
bool ShardedHashMapT<KeyPolicy>::normalize_values(std::function<EntryRef(EntryRef)> normalize) {
    bool changed = false;
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_relaxed);
        if (map != nullptr) {
            changed |= map->normalize_values(normalize);
        }
    }
    return changed;
}

template <typename KeyPolicy>
bool ShardedHashMapT<KeyPolicy>::normalize_values(std::function<void(std::vector<EntryRef>&)> normalize,
                                                  const EntryRefFilter&                       filter) {
    bool changed = false;
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_relaxed);
        if (map != nullptr) {
            changed |= map->normalize_values(normalize, filter);
        }
    }
    return changed;
}

template <typename KeyPolicy>
void ShardedHashMapT<KeyPolicy>::foreach_value(std::function<void(const std::vector<EntryRef>&)> callback,
                                               const EntryRefFilter&                             filter) {
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_acquire);
        if (map != nullptr) {
            map->foreach_value(callback, filter);
        }
    }
}

template <typename KeyPolicy>
bool ShardedHashMapT<KeyPolicy>::has_held_buffers() const {
    return _gen_holder.get_held_bytes() != 0;
}

template <typename KeyPolicy>
void ShardedHashMapT<KeyPolicy>::compact_worst_shard() {
    size_t worst_index = 0u;
    size_t worst_dead_bytes = 0u;
    for (size_t i = 0; i < num_shards; ++i) {
        auto map = _maps[i].load(std::memory_order_relaxed);
        if (map != nullptr) {
            auto memory_usage = map->get_memory_usage();
            if (memory_usage.deadBytes() > worst_dead_bytes) {
                worst_index = i;
                worst_dead_bytes = memory_usage.deadBytes();
            }
        }
    }
    if (worst_dead_bytes > 0u) {
        alloc_shard(worst_index);
    }
}

template class ShardedHashMapT<EntryRefHashKeyPolicy>;
template class ShardedHashMapT<U32HashKeyPolicy>;

} // namespace vespalib::datastore
