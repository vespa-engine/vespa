// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "i_posting_list_refs.h"

#include <vespa/vespalib/datastore/sharded_hash_map.h>
#include <vespa/vespalib/util/generation_hold_list.h>
#include <vespa/vespalib/util/memoryusage.h>
#include <vespa/vespalib/util/string_id.h>

namespace vespalib::datastore {
class CompactionStrategy;
}

namespace search::attribute {

/**
 * Dictionary mapping from string ids (cf. vespalib::SharedStringRepo) to
 * posting lists in a posting store (cf. search::attribute::PostingStore).
 * Used for exact match only; there is no ordering of the keys.
 *
 * The dictionary owns a reference to each string id used as key, so a
 * string id is not reused for another string while it is a key, nor
 * while a reader might still see a removed entry. The reference is
 * released when the generation where the entry was removed is no longer
 * in use.
 *
 * This structure supports one writer and many readers.
 *
 * A reader must own an appropriate GenerationGuard to ensure
 * that memory is held while it can be accessed by reader.
 */
class StringIdPostingDictionary : public IPostingListRefs {
public:
    using CompactionStrategy = vespalib::datastore::CompactionStrategy;
    using Generation = vespalib::Generation;
    using string_id = vespalib::string_id;

private:
    using HashMap = vespalib::datastore::U32ShardedHashMap;
    using IdHoldList = vespalib::GenerationHoldList<string_id, false, true>;

    HashMap    _hash_map;
    IdHoldList _id_hold_list;
    bool       _compact;

    void hold_id(string_id id);

public:
    StringIdPostingDictionary();
    ~StringIdPostingDictionary() override;

    /*
     * Reader: returns the posting list for the given string id, or an
     * invalid ref if there is none.
     */
    EntryRef find(string_id id) const noexcept;
    /*
     * Writer: call the updater function with the current posting list
     * for the given string id (an invalid ref if there is none) and
     * store the returned posting list. An entry is added when needed,
     * and removed when the returned posting list is an invalid ref.
     */
    void update_posting_list(string_id id, const std::function<EntryRef(EntryRef)>& updater);
    /*
     * Writer: call the clearer function for each posting list, and
     * remove all entries.
     */
    void clear_all_posting_lists(const std::function<void(EntryRef)>& clearer);
    // Writer: call callback for each (string id, posting list) entry, in no particular order.
    void foreach_entry(const std::function<void(string_id, EntryRef)>& callback) const;
    size_t size() const noexcept { return _hash_map.size(); }

    bool normalize_posting_lists(std::function<void(std::vector<EntryRef>&)> normalize,
                                 const EntryRefFilter&                       filter) override;
    void foreach_posting_list(std::function<void(const std::vector<EntryRef>&)> callback,
                              const EntryRefFilter&                             filter) override;

    void assign_generation(Generation current_gen);
    void reclaim_memory(Generation oldest_used_gen);
    vespalib::MemoryUsage get_memory_usage() const;
    vespalib::MemoryUsage update_stat(const CompactionStrategy& compaction_strategy);
    // Compact the worst shard if update_stat() found that compaction is needed.
    bool consider_compact();
};

} // namespace search::attribute
