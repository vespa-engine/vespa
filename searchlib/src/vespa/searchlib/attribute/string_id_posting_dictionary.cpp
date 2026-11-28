// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "string_id_posting_dictionary.h"

#include <vespa/vespalib/datastore/compaction_strategy.h>
#include <vespa/vespalib/util/shared_string_repo.h>

#include <vespa/vespalib/util/generation_hold_list.hpp>

#include <bit>
#include <type_traits>

using vespalib::SharedStringRepo;
using vespalib::string_id;

namespace search::attribute {

namespace {

static_assert(sizeof(string_id) == sizeof(uint32_t));
static_assert(std::is_trivially_copyable_v<string_id>);

// The hash map keys are the raw values of the string ids.
uint32_t to_key(string_id id) noexcept {
    return id.value();
}

string_id from_key(uint32_t key) noexcept {
    return std::bit_cast<string_id>(key);
}

void release_id(string_id id) noexcept {
    SharedStringRepo::unsafe_reclaim(id);
}

} // namespace

StringIdPostingDictionary::StringIdPostingDictionary() : _hash_map(), _id_hold_list(), _compact(false) {
}

StringIdPostingDictionary::~StringIdPostingDictionary() {
    // No readers can be present here.
    _hash_map.foreach_key([](uint32_t key) noexcept { release_id(from_key(key)); });
    _id_hold_list.reclaim_all(release_id);
}

void StringIdPostingDictionary::hold_id(string_id id) {
    _id_hold_list.insert(id);
}

vespalib::datastore::EntryRef StringIdPostingDictionary::find(string_id id) const noexcept {
    auto* kv = _hash_map.find(to_key(id));
    return (kv != nullptr) ? kv->second.load_acquire() : EntryRef();
}

void StringIdPostingDictionary::update_posting_list(string_id id, const std::function<EntryRef(EntryRef)>& updater) {
    uint32_t key = to_key(id);
    auto*    kv = _hash_map.find(key);
    if (kv == nullptr) {
        EntryRef new_ref = updater(EntryRef());
        if (new_ref.valid()) {
            auto& added = _hash_map.add(key);
            SharedStringRepo::unsafe_copy(id);
            added.second.store_release(new_ref);
        }
        return;
    }
    EntryRef old_ref = kv->second.load_relaxed();
    EntryRef new_ref = updater(old_ref);
    if (!new_ref.valid()) {
        _hash_map.remove(key);
        hold_id(id);
    } else if (new_ref != old_ref) {
        kv->second.store_release(new_ref);
    }
}

void StringIdPostingDictionary::clear_all_posting_lists(const std::function<void(EntryRef)>& clearer) {
    std::vector<uint32_t> keys;
    keys.reserve(_hash_map.size());
    _hash_map.foreach_key([&keys](uint32_t key) { keys.push_back(key); });
    for (uint32_t key : keys) {
        auto* kv = _hash_map.remove(key);
        clearer(kv->second.load_relaxed());
        hold_id(from_key(key));
    }
}

void StringIdPostingDictionary::foreach_entry(const std::function<void(string_id, EntryRef)>& callback) const {
    _hash_map.foreach_kv([&callback](uint32_t key, EntryRef ref) { callback(from_key(key), ref); });
}

bool StringIdPostingDictionary::normalize_posting_lists(std::function<void(std::vector<EntryRef>&)> normalize,
                                                        const EntryRefFilter&                       filter) {
    return _hash_map.normalize_values(std::move(normalize), filter);
}

void StringIdPostingDictionary::foreach_posting_list(std::function<void(const std::vector<EntryRef>&)> callback,
                                                     const EntryRefFilter&                             filter) {
    _hash_map.foreach_value(std::move(callback), filter);
}

void StringIdPostingDictionary::assign_generation(Generation current_gen) {
    _hash_map.assign_generation(current_gen);
    _id_hold_list.assign_generation(current_gen);
}

void StringIdPostingDictionary::reclaim_memory(Generation oldest_used_gen) {
    _hash_map.reclaim_memory(oldest_used_gen);
    _id_hold_list.reclaim(oldest_used_gen, release_id);
}

vespalib::MemoryUsage StringIdPostingDictionary::get_memory_usage() const {
    auto memory_usage = _hash_map.get_memory_usage();
    memory_usage.merge(_id_hold_list.get_memory_usage());
    return memory_usage;
}

vespalib::MemoryUsage StringIdPostingDictionary::update_stat(const CompactionStrategy& compaction_strategy) {
    // Only the hash map can be compacted, so the decision is based on its memory usage alone.
    _compact = compaction_strategy.should_compact_memory(_hash_map.get_memory_usage());
    return get_memory_usage();
}

bool StringIdPostingDictionary::consider_compact() {
    if (!_compact || _hash_map.has_held_buffers()) {
        return false;
    }
    _hash_map.compact_worst_shard();
    _compact = false;
    return true;
}

} // namespace search::attribute

namespace vespalib {
template class GenerationHoldList<string_id, false, true>;
}
