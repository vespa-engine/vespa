// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/vespalib/datastore/entry_ref_filter.h>
#include <vespa/vespalib/datastore/sharded_hash_map.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/generationhandler.h>
#include <vespa/vespalib/util/lambdatask.h>
#include <vespa/vespalib/util/memoryusage.h>
#include <vespa/vespalib/util/rand48.h>
#include <vespa/vespalib/util/threadstackexecutor.h>

#include <algorithm>
#include <thread>

#include <vespa/log/log.h>
LOG_SETUP("vespalib_datastore_u32_sharded_hash_map_test");

using vespalib::GenerationHandler;
using vespalib::makeLambdaTask;
using vespalib::datastore::EntryRef;
using vespalib::datastore::EntryRefFilter;
using vespalib::datastore::U32ShardedHashMap;
using RefT = vespalib::datastore::EntryRefT<22>;

namespace {

// Value stored for a key, used to check that readers see consistent entries.
EntryRef value_for_key(uint32_t key) {
    return RefT(key % RefT::offsetSize(), key % 4);
}

void consider_yield(uint32_t i) {
    if ((i % 1000) == 0) {
        // Need to yield sometimes to avoid livelock when running unit test with valgrind
        std::this_thread::yield();
    }
}

} // namespace

class U32ShardedHashMapTest : public ::testing::Test {
protected:
    GenerationHandler             _generation_handler;
    U32ShardedHashMap             _hash_map;
    vespalib::ThreadStackExecutor _writer;  // 1 write thread
    vespalib::ThreadStackExecutor _readers; // multiple reader threads
    vespalib::Rand48              _rnd;
    uint32_t                      _key_limit;
    std::atomic<long>             _read_seed;
    std::atomic<long>             _found_count;
    std::atomic<int>              _stop_read;

    U32ShardedHashMapTest();
    ~U32ShardedHashMapTest() override;
    void commit();
    void insert(uint32_t key);
    bool remove(uint32_t key);
    EntryRef lookup(uint32_t key) const;
    void read_work();
    void write_work(uint32_t cnt);
};

U32ShardedHashMapTest::U32ShardedHashMapTest()
    : _generation_handler(),
      _hash_map(),
      _writer(1),
      _readers(4),
      _rnd(),
      _key_limit(100000),
      _read_seed(50),
      _found_count(0),
      _stop_read(0) {
    _rnd.srand48(32);
}

U32ShardedHashMapTest::~U32ShardedHashMapTest() {
    _readers.sync();
    _readers.shutdown();
    _writer.sync();
    _writer.shutdown();
    commit();
}

void U32ShardedHashMapTest::commit() {
    _hash_map.assign_generation(_generation_handler.getCurrentGeneration());
    _generation_handler.incGeneration();
    _hash_map.reclaim_memory(_generation_handler.get_oldest_used_generation());
}

void U32ShardedHashMapTest::insert(uint32_t key) {
    auto& kv = _hash_map.add(key);
    EXPECT_EQ(key, kv.first.load_relaxed());
    if (!kv.second.load_relaxed().valid()) {
        kv.second.store_release(value_for_key(key));
    }
}

bool U32ShardedHashMapTest::remove(uint32_t key) {
    auto* kv = _hash_map.remove(key);
    if (kv == nullptr) {
        return false;
    }
    EXPECT_EQ(key, kv->first.load_relaxed());
    EXPECT_EQ(value_for_key(key), kv->second.load_relaxed());
    return true;
}

EntryRef U32ShardedHashMapTest::lookup(uint32_t key) const {
    auto* kv = _hash_map.find(key);
    return (kv != nullptr) ? kv->second.load_acquire() : EntryRef();
}

void U32ShardedHashMapTest::read_work() {
    vespalib::Rand48 rnd;
    long             found = 0;
    rnd.srand48(++_read_seed);
    for (uint32_t i = 0; _stop_read.load() == 0; ++i) {
        auto     guard = _generation_handler.takeGuard();
        uint32_t key = rnd.lrand48() % (_key_limit + 1);
        auto*    kv = _hash_map.find(key);
        if (kv != nullptr) {
            EXPECT_EQ(key, kv->first.load_acquire());
            auto value = kv->second.load_acquire();
            // The value is set right after the key is inserted.
            if (value.valid()) {
                EXPECT_EQ(value_for_key(key), value);
                ++found;
            }
        }
        consider_yield(i);
    }
    _found_count += found;
}

void U32ShardedHashMapTest::write_work(uint32_t cnt) {
    for (uint32_t i = 0; i < cnt; ++i) {
        uint32_t key = _rnd.lrand48() % _key_limit;
        if ((_rnd.lrand48() & 1) == 0) {
            insert(key);
        } else {
            remove(key);
        }
        commit();
        consider_yield(i);
    }
    _stop_read = 1;
    LOG(info, "done %u write work", cnt);
}

TEST_F(U32ShardedHashMapTest, add_find_and_remove) {
    EXPECT_EQ(0u, _hash_map.size());
    EXPECT_EQ(nullptr, _hash_map.find(0u));
    insert(0u); // zero is a valid key
    insert(7u);
    insert(std::numeric_limits<uint32_t>::max());
    EXPECT_EQ(3u, _hash_map.size());
    EXPECT_EQ(value_for_key(0u), lookup(0u));
    EXPECT_EQ(value_for_key(7u), lookup(7u));
    EXPECT_EQ(value_for_key(std::numeric_limits<uint32_t>::max()), lookup(std::numeric_limits<uint32_t>::max()));
    EXPECT_EQ(nullptr, _hash_map.find(8u));
    EXPECT_TRUE(remove(7u));
    EXPECT_FALSE(remove(7u));
    EXPECT_EQ(nullptr, _hash_map.find(7u));
    EXPECT_EQ(2u, _hash_map.size());
    EXPECT_TRUE(remove(0u));
    EXPECT_TRUE(remove(std::numeric_limits<uint32_t>::max()));
    EXPECT_EQ(0u, _hash_map.size());
}

TEST_F(U32ShardedHashMapTest, add_returns_existing_entry) {
    auto& kv = _hash_map.add(42u);
    kv.second.store_release(value_for_key(42u));
    auto& kv2 = _hash_map.add(42u);
    EXPECT_EQ(&kv, &kv2);
    EXPECT_EQ(value_for_key(42u), kv2.second.load_relaxed());
    EXPECT_EQ(1u, _hash_map.size());
}

TEST_F(U32ShardedHashMapTest, many_keys_survive_shard_growth) {
    constexpr uint32_t num_keys = 20000;
    for (uint32_t i = 0; i < num_keys; ++i) {
        insert(i * 3);
    }
    commit();
    EXPECT_EQ(num_keys, _hash_map.size());
    for (uint32_t i = 0; i < num_keys; ++i) {
        ASSERT_EQ(value_for_key(i * 3), lookup(i * 3)) << "key " << i * 3;
        ASSERT_EQ(nullptr, _hash_map.find(i * 3 + 1));
    }
    std::vector<uint32_t> keys;
    _hash_map.foreach_key([&keys](uint32_t key) { keys.push_back(key); });
    std::sort(keys.begin(), keys.end());
    ASSERT_EQ(num_keys, keys.size());
    for (uint32_t i = 0; i < num_keys; ++i) {
        EXPECT_EQ(i * 3, keys[i]);
    }
}

TEST_F(U32ShardedHashMapTest, foreach_kv_visits_all_entries) {
    for (uint32_t i = 0; i < 100; ++i) {
        insert(i * 7);
    }
    remove(14u);
    commit();
    std::vector<std::pair<uint32_t, EntryRef>> entries;
    _hash_map.foreach_kv([&entries](uint32_t key, EntryRef value) { entries.emplace_back(key, value); });
    std::sort(entries.begin(), entries.end(), [](auto& a, auto& b) { return a.first < b.first; });
    std::vector<std::pair<uint32_t, EntryRef>> exp;
    for (uint32_t i = 0; i < 100; ++i) {
        if (i != 2) {
            exp.emplace_back(i * 7, value_for_key(i * 7));
        }
    }
    EXPECT_EQ(exp, entries);
}

TEST_F(U32ShardedHashMapTest, removed_nodes_are_held_until_reclaimed) {
    for (uint32_t i = 0; i < 50; ++i) {
        insert(i);
    }
    commit();
    auto guard = _generation_handler.takeGuard();
    for (uint32_t i = 10; i < 50; ++i) {
        EXPECT_TRUE(remove(i));
    }
    commit();
    auto usage = _hash_map.get_memory_usage();
    EXPECT_EQ(0u, usage.deadBytes());
    EXPECT_LT(0u, usage.allocatedBytesOnHold());
    guard = vespalib::GenerationGuard();
    commit();
    usage = _hash_map.get_memory_usage();
    EXPECT_LT(0u, usage.deadBytes());
    EXPECT_EQ(0u, usage.allocatedBytesOnHold());
    // Freed nodes are reused
    insert(100u);
    EXPECT_EQ(value_for_key(100u), lookup(100u));
    _hash_map.compact_worst_shard();
    commit();
    EXPECT_EQ(11u, _hash_map.size());
    for (uint32_t i = 0; i < 10; ++i) {
        EXPECT_EQ(value_for_key(i), lookup(i));
    }
    EXPECT_EQ(value_for_key(100u), lookup(100u));
}

TEST_F(U32ShardedHashMapTest, normalize_and_foreach_values_use_filter) {
    constexpr uint32_t num_keys = 1200; // Triggers multiple callbacks
    for (uint32_t i = 0; i < num_keys; ++i) {
        insert(i);
    }
    EntryRefFilter filter(RefT::numBuffers(), RefT::offset_bits);
    filter.add_buffer(3);
    std::vector<EntryRef> seen;
    _hash_map.foreach_value(
        [&seen](const std::vector<EntryRef>& refs) { seen.insert(seen.end(), refs.begin(), refs.end()); }, filter);
    EXPECT_EQ(num_keys / 4, seen.size());
    EXPECT_TRUE(_hash_map.normalize_values(
        [](std::vector<EntryRef>& refs) noexcept {
            for (auto& ref : refs) {
                RefT iref(ref);
                ref = RefT(iref.offset() + 1, iref.bufferId());
            }
        },
        filter));
    for (uint32_t i = 0; i < num_keys; ++i) {
        RefT exp(value_for_key(i));
        if (exp.bufferId() == 3) {
            exp = RefT(exp.offset() + 1, exp.bufferId());
        }
        ASSERT_EQ(EntryRef(exp), lookup(i));
    }
    EXPECT_TRUE(_hash_map.normalize_values([](EntryRef) noexcept { return EntryRef(); }));
    for (uint32_t i = 0; i < num_keys; ++i) {
        ASSERT_FALSE(lookup(i).valid());
    }
}

TEST_F(U32ShardedHashMapTest, multi_threaded_readers_during_updates) {
    uint32_t cnt = 200000;
    _writer.execute(makeLambdaTask([this, cnt]() { write_work(cnt); }));
    for (size_t i = 0; i < 4; ++i) {
        _readers.execute(makeLambdaTask([this]() { read_work(); }));
    }
    _writer.sync();
    _readers.sync();
    LOG(info, "found_count=%ld", _found_count.load());
}

GTEST_MAIN_RUN_ALL_TESTS()
