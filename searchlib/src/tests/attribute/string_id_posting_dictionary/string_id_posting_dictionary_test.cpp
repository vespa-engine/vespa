// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/searchcommon/attribute/config.h>
#include <vespa/searchcommon/attribute/status.h>
#include <vespa/searchlib/attribute/i_docid_with_weight_posting_store.h>
#include <vespa/searchlib/attribute/postingstore.h>
#include <vespa/searchlib/attribute/string_id_posting_dictionary.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/generationhandler.h>
#include <vespa/vespalib/util/shared_string_repo.h>

#include <vespa/searchlib/attribute/postingstore.hpp>
#include <vespa/searchlib/attribute/string_id_direct_posting_store_adapter.hpp>
#include <vespa/vespalib/btree/btreenode.hpp>
#include <vespa/vespalib/btree/btreerootbase.hpp>
#include <vespa/vespalib/datastore/buffer_type.hpp>

#include <memory>
#include <string>
#include <vector>

using vespalib::GenerationGuard;
using vespalib::GenerationHandler;
using vespalib::SharedStringRepo;
using vespalib::datastore::CompactionStrategy;
using vespalib::datastore::EntryRef;

namespace search::attribute {

using MyPostingStore = PostingStore<int32_t>;
using MyAdapter = StringIdDirectPostingStoreAdapter<IDocidWithWeightPostingStore, MyPostingStore>;
using Handle = SharedStringRepo::Handle;

namespace {

constexpr uint32_t lid_limit = 20000;
constexpr uint32_t huge_sequence_length = 800;

size_t active_string_ids() {
    return SharedStringRepo::stats().active_entries;
}

} // namespace

class StringIdPostingDictionaryTest : public ::testing::Test {
protected:
    GenerationHandler         _gen_handler;
    Config                    _config;
    Status                    _status;
    StringIdPostingDictionary _dict;
    MyPostingStore            _store;

    StringIdPostingDictionaryTest();
    ~StringIdPostingDictionaryTest() override;

    void inc_generation() {
        _store.freeze();
        _dict.assign_generation(_gen_handler.getCurrentGeneration());
        _store.assign_generation(_gen_handler.getCurrentGeneration());
        _gen_handler.incGeneration();
        _dict.reclaim_memory(_gen_handler.get_oldest_used_generation());
        _store.reclaim_memory(_gen_handler.get_oldest_used_generation());
    }

    void add(const Handle& label, uint32_t start_docid, uint32_t end_docid, int32_t weight = 1) {
        std::vector<MyPostingStore::KeyDataType> additions;
        for (uint32_t docid = start_docid; docid < end_docid; ++docid) {
            additions.emplace_back(docid, weight);
        }
        _dict.update_posting_list(label.id(), [this, &additions](EntryRef ref) {
            _store.apply(ref, additions.data(), additions.data() + additions.size(), nullptr, nullptr);
            return ref;
        });
    }

    void remove(const Handle& label, uint32_t start_docid, uint32_t end_docid) {
        std::vector<MyPostingStore::KeyType> removals;
        for (uint32_t docid = start_docid; docid < end_docid; ++docid) {
            removals.emplace_back(docid);
        }
        _dict.update_posting_list(label.id(), [this, &removals](EntryRef ref) {
            _store.apply(ref, nullptr, nullptr, removals.data(), removals.data() + removals.size());
            return ref;
        });
    }

    std::vector<uint32_t> get_docids(const Handle& label) const {
        std::vector<uint32_t> docids;
        auto                  ref = _dict.find(label.id());
        if (ref.valid()) {
            _store.foreach_frozen_key(ref, [&docids](uint32_t docid) { docids.emplace_back(docid); });
        }
        return docids;
    }

    static std::vector<uint32_t> make_docids(uint32_t start_docid, uint32_t end_docid) {
        std::vector<uint32_t> docids;
        for (uint32_t docid = start_docid; docid < end_docid; ++docid) {
            docids.emplace_back(docid);
        }
        return docids;
    }
};

StringIdPostingDictionaryTest::StringIdPostingDictionaryTest()
    : _gen_handler(), _config(), _status(), _dict(), _store(_dict, _status, _config) {
    _store.resizeBitVectors(lid_limit, lid_limit);
}

StringIdPostingDictionaryTest::~StringIdPostingDictionaryTest() {
    _dict.clear_all_posting_lists([this](EntryRef ref) { _store.clear(ref); });
    _store.clearBuilder();
    inc_generation();
}

TEST_F(StringIdPostingDictionaryTest, postings_are_added_and_removed) {
    Handle foo("foo");
    Handle bar("bar");
    Handle baz("baz");
    add(foo, 1, 4);
    add(bar, 3, 6);
    inc_generation();
    EXPECT_EQ(2u, _dict.size());
    EXPECT_EQ(make_docids(1, 4), get_docids(foo));
    EXPECT_EQ(make_docids(3, 6), get_docids(bar));
    EXPECT_FALSE(_dict.find(baz.id()).valid());
    remove(foo, 1, 3);
    inc_generation();
    EXPECT_EQ(make_docids(3, 4), get_docids(foo));
    remove(foo, 3, 4);
    inc_generation();
    EXPECT_EQ(1u, _dict.size());
    EXPECT_FALSE(_dict.find(foo.id()).valid());
    // Removing from a missing posting list does not add an entry
    remove(baz, 1, 2);
    EXPECT_EQ(1u, _dict.size());
    // Re-adding a removed label works
    add(foo, 7, 8);
    inc_generation();
    EXPECT_EQ(2u, _dict.size());
    EXPECT_EQ(make_docids(7, 8), get_docids(foo));
}

TEST_F(StringIdPostingDictionaryTest, empty_string_is_a_valid_key) {
    Handle empty("");
    EXPECT_EQ(0u, empty.id().value());
    add(empty, 2, 3);
    inc_generation();
    EXPECT_EQ(make_docids(2, 3), get_docids(empty));
    remove(empty, 2, 3);
    inc_generation();
    EXPECT_EQ(0u, _dict.size());
}

TEST_F(StringIdPostingDictionaryTest, foreach_entry_visits_all_entries) {
    Handle foo("foo");
    Handle bar("bar");
    add(foo, 1, 2);
    add(bar, 1, 3);
    std::vector<std::pair<std::string, size_t>> entries;
    _dict.foreach_entry([this, &entries](vespalib::string_id id, EntryRef ref) {
        entries.emplace_back(Handle::string_from_id(id), _store.size(ref));
    });
    std::sort(entries.begin(), entries.end());
    std::vector<std::pair<std::string, size_t>> exp{{"bar", 2}, {"foo", 1}};
    EXPECT_EQ(exp, entries);
}

TEST_F(StringIdPostingDictionaryTest, dictionary_keeps_string_ids_alive_until_reclaimed) {
    if (!SharedStringRepo::will_reclaim()) {
        GTEST_SKIP() << "string ids are never reclaimed";
    }
    auto baseline = active_string_ids();
    auto handle = std::make_unique<Handle>("a label only used by this test");
    auto id = handle->id();
    EXPECT_EQ(baseline + 1, active_string_ids());
    add(*handle, 1, 3);
    handle.reset();
    inc_generation();
    // Still referenced by the dictionary
    EXPECT_EQ(baseline + 1, active_string_ids());
    EXPECT_EQ("a label only used by this test", Handle::string_from_id(id));
    auto guard = _gen_handler.takeGuard();
    {
        Handle label("a label only used by this test");
        EXPECT_EQ(id, label.id());
        remove(label, 1, 3);
    }
    EXPECT_EQ(0u, _dict.size());
    inc_generation();
    // A reader might still see the removed entry
    EXPECT_EQ(baseline + 1, active_string_ids());
    guard = GenerationGuard();
    inc_generation();
    EXPECT_EQ(baseline, active_string_ids());
}

TEST_F(StringIdPostingDictionaryTest, memory_usage_includes_held_string_ids) {
    constexpr uint32_t  num_labels = 100;
    std::vector<Handle> labels;
    for (uint32_t i = 0; i < num_labels; ++i) {
        labels.emplace_back("label" + std::to_string(i));
        add(labels.back(), 1, 2);
    }
    inc_generation();
    auto used_before = _dict.get_memory_usage().usedBytes();
    for (uint32_t i = 0; i < num_labels; ++i) {
        remove(labels[i], 1, 2);
    }
    // Removing entries does not change the memory used by the hash map nodes,
    // but the removed string ids are held.
    EXPECT_LE(used_before + num_labels * sizeof(vespalib::string_id), _dict.get_memory_usage().usedBytes());
    inc_generation();
    EXPECT_EQ(used_before, _dict.get_memory_usage().usedBytes());
}

TEST_F(StringIdPostingDictionaryTest, clear_all_posting_lists_releases_string_ids) {
    if (!SharedStringRepo::will_reclaim()) {
        GTEST_SKIP() << "string ids are never reclaimed";
    }
    auto baseline = active_string_ids();
    add(Handle("label 1 only used by this test"), 1, 3);
    add(Handle("label 2 only used by this test"), 1, huge_sequence_length);
    EXPECT_EQ(baseline + 2, active_string_ids());
    _dict.clear_all_posting_lists([this](EntryRef ref) { _store.clear(ref); });
    EXPECT_EQ(0u, _dict.size());
    inc_generation();
    EXPECT_EQ(baseline, active_string_ids());
}

TEST_F(StringIdPostingDictionaryTest, destructor_releases_string_ids) {
    if (!SharedStringRepo::will_reclaim()) {
        GTEST_SKIP() << "string ids are never reclaimed";
    }
    auto baseline = active_string_ids();
    {
        StringIdPostingDictionary dict;
        dict.update_posting_list(Handle("label 1 only used by this test").id(),
                                 [](EntryRef) noexcept { return EntryRef(1u); });
        dict.update_posting_list(Handle("label 2 only used by this test").id(),
                                 [](EntryRef) noexcept { return EntryRef(2u); });
        // Hold the id for label 2
        dict.update_posting_list(Handle("label 2 only used by this test").id(),
                                 [](EntryRef) noexcept { return EntryRef(); });
        EXPECT_EQ(baseline + 2, active_string_ids());
    }
    EXPECT_EQ(baseline, active_string_ids());
}

TEST_F(StringIdPostingDictionaryTest, bitvector_posting_lists_are_handled) {
    Handle foo("foo");
    add(foo, 1, 1 + huge_sequence_length);
    inc_generation();
    auto ref = _dict.find(foo.id());
    EXPECT_TRUE(_store.has_bitvector(ref));
    EXPECT_EQ(make_docids(1, 1 + huge_sequence_length), get_docids(foo));
    // Growing the lid space rewrites bitvector refs via the dictionary
    _store.resizeBitVectors(2 * lid_limit, 2 * lid_limit);
    inc_generation();
    EXPECT_EQ(make_docids(1, 1 + huge_sequence_length), get_docids(foo));
    remove(foo, 1, huge_sequence_length);
    inc_generation();
    ref = _dict.find(foo.id());
    EXPECT_FALSE(_store.has_bitvector(ref));
    EXPECT_EQ(make_docids(huge_sequence_length, huge_sequence_length + 1), get_docids(foo));
}

TEST_F(StringIdPostingDictionaryTest, posting_lists_are_compacted) {
    std::vector<Handle> labels;
    for (uint32_t i = 0; i < 2000; ++i) {
        labels.emplace_back("label" + std::to_string(i));
        add(labels.back(), 1, 1 + (i % 20));
    }
    Handle big("big");
    add(big, 1, 1 + huge_sequence_length);
    for (uint32_t i = 0; i < 2000; i += 2) {
        remove(labels[i], 1, 1 + (i % 20));
    }
    inc_generation();
    auto               usage_before = _store.getMemoryUsage();
    CompactionStrategy compaction_strategy(0.05, 0.2);
    bool               compaction_done = false;
    for (uint32_t pass = 0; pass < 45; ++pass) {
        _store.update_stat(compaction_strategy);
        if (!_store.consider_compact_worst_buffers(compaction_strategy) &&
            !_store.consider_compact_worst_btree_nodes(compaction_strategy))
        {
            compaction_done = true;
            break;
        }
        inc_generation();
    }
    EXPECT_TRUE(compaction_done);
    auto usage_after = _store.getMemoryUsage();
    EXPECT_GT(usage_before.total.deadBytes(), usage_after.total.deadBytes());
    for (uint32_t i = 0; i < 2000; ++i) {
        if ((i % 2) == 0) {
            EXPECT_FALSE(_dict.find(labels[i].id()).valid());
        } else {
            EXPECT_EQ(make_docids(1, 1 + (i % 20)), get_docids(labels[i]));
        }
    }
    EXPECT_EQ(make_docids(1, 1 + huge_sequence_length), get_docids(big));
}

TEST_F(StringIdPostingDictionaryTest, dictionary_is_compacted) {
    // Enough dead entries to pass the dead bytes slack of the compaction strategy
    constexpr uint32_t  num_labels = 20000;
    std::vector<Handle> labels;
    for (uint32_t i = 0; i < num_labels; ++i) {
        labels.emplace_back("label" + std::to_string(i));
        add(labels.back(), 1, 2);
    }
    for (uint32_t i = 0; i < num_labels; ++i) {
        if ((i % 10) != 0) {
            remove(labels[i], 1, 2);
        }
    }
    inc_generation();
    CompactionStrategy compaction_strategy(0.05, 0.2);
    auto               usage_before = _dict.update_stat(compaction_strategy);
    uint32_t           compactions = 0;
    while (compactions < 10 && _dict.consider_compact()) {
        ++compactions;
        EXPECT_FALSE(_dict.consider_compact());
        inc_generation();
        _dict.update_stat(compaction_strategy);
    }
    EXPECT_LT(0u, compactions);
    EXPECT_GT(10u, compactions);
    auto usage_after = _dict.get_memory_usage();
    EXPECT_GT(usage_before.deadBytes(), usage_after.deadBytes());
    EXPECT_EQ(num_labels / 10, _dict.size());
    for (uint32_t i = 0; i < num_labels; ++i) {
        if ((i % 10) == 0) {
            EXPECT_EQ(make_docids(1, 2), get_docids(labels[i]));
        } else {
            EXPECT_FALSE(_dict.find(labels[i].id()).valid());
        }
    }
}

TEST_F(StringIdPostingDictionaryTest, adapter_looks_up_posting_lists) {
    Handle                              foo("foo");
    Handle                              big("big");
    MyAdapter                           adapter(_store, _dict, _config.getIsFilter());
    const IDocidWithWeightPostingStore& store = adapter;
    add(foo, 1, 4, 7);
    add(foo, 4, 5, -3);
    add(big, 1, 1 + huge_sequence_length);
    inc_generation();
    auto snapshot = adapter.get_dictionary_snapshot();
    EXPECT_FALSE(snapshot.valid());
    EXPECT_TRUE(adapter.has_always_btree_iterator());

    auto result = store.lookup("foo", snapshot);
    EXPECT_TRUE(result.posting_idx.valid());
    EXPECT_EQ(4u, result.posting_size);
    EXPECT_EQ(-3, result.min_weight);
    EXPECT_EQ(7, result.max_weight);
    EXPECT_EQ(foo.id().value(), result.enum_handle);
    EXPECT_FALSE(adapter.has_bitvector(result.posting_idx));
    EXPECT_TRUE(adapter.has_btree_iterator(result.posting_idx));
    std::vector<std::pair<uint32_t, int32_t>> postings;
    for (auto itr = adapter.create(result.posting_idx); itr.valid(); ++itr) {
        postings.emplace_back(itr.getKey(), itr.getData());
    }
    std::vector<std::pair<uint32_t, int32_t>> exp_postings{{1, 7}, {2, 7}, {3, 7}, {4, -3}};
    EXPECT_EQ(exp_postings, postings);
    using EnumHandle = IDirectPostingStore::EnumHandle;
    std::vector<EnumHandle> folded;
    adapter.collect_folded(result.enum_handle, snapshot,
                           [&folded](EnumHandle handle) { folded.emplace_back(handle); });
    EXPECT_EQ(std::vector<EnumHandle>(1, result.enum_handle), folded);

    auto big_result = store.lookup("big", snapshot);
    EXPECT_EQ(huge_sequence_length, big_result.posting_size);
    EXPECT_TRUE(adapter.has_bitvector(big_result.posting_idx));

    EXPECT_FALSE(store.lookup("missing", snapshot).posting_idx.valid());
    EXPECT_FALSE(store.lookup("Foo", snapshot).posting_idx.valid());
}

TEST_F(StringIdPostingDictionaryTest, adapter_looks_up_empty_string) {
    Handle                              empty("");
    MyAdapter                           adapter(_store, _dict, _config.getIsFilter());
    const IDocidWithWeightPostingStore& store = adapter;
    auto                                snapshot = adapter.get_dictionary_snapshot();
    EXPECT_FALSE(store.lookup("", snapshot).posting_idx.valid());
    add(empty, 2, 3, 5);
    inc_generation();
    auto result = store.lookup("", snapshot);
    EXPECT_TRUE(result.posting_idx.valid());
    EXPECT_EQ(1u, result.posting_size);
    // The string id of the empty string is 0, which is a valid enum handle.
    EXPECT_EQ(0u, result.enum_handle);
}

} // namespace search::attribute

GTEST_MAIN_RUN_ALL_TESTS()
