// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/generationholder.h>

#include <vespa/vespalib/util/generation_hold_list.hpp>

#include <cstdint>

using namespace vespalib;

using MyElem = GenerationHeldBase;

TEST(GenerationHolderTest, holding_of_unique_ptr_elements_with_tracking_of_held_bytes) {
    GenerationHolder h;
    h.insert(std::make_unique<MyElem>(3));
    h.assign_generation(Generation(0));
    h.insert(std::make_unique<MyElem>(5));
    h.assign_generation(Generation(1));
    h.insert(std::make_unique<MyElem>(7));
    h.assign_generation(Generation(2));
    h.insert(std::make_unique<MyElem>(11));
    h.assign_generation(Generation(4));
    EXPECT_EQ(3 + 5 + 7 + 11, h.get_held_bytes());

    h.reclaim(Generation(0));
    EXPECT_EQ(3 + 5 + 7 + 11, h.get_held_bytes());
    h.reclaim(Generation(1));
    EXPECT_EQ(5 + 7 + 11, h.get_held_bytes());
    h.reclaim(Generation(2));
    EXPECT_EQ(7 + 11, h.get_held_bytes());

    h.insert(std::make_unique<MyElem>(13));
    h.assign_generation(Generation(6));
    EXPECT_EQ(7 + 11 + 13, h.get_held_bytes());

    h.reclaim(Generation(6));
    EXPECT_EQ(13, h.get_held_bytes());
    h.reclaim(Generation(7));
    EXPECT_EQ(0, h.get_held_bytes());
    h.reclaim(Generation(7));
    EXPECT_EQ(0, h.get_held_bytes());
}

TEST(GenerationHolderTest, reclaim_all_clears_everything) {
    GenerationHolder h;
    h.insert(std::make_unique<MyElem>(3));
    h.insert(std::make_unique<MyElem>(5));
    h.assign_generation(Generation(1));
    h.reclaim_all();
    EXPECT_EQ(0, h.get_held_bytes());
}

using IntVector = std::vector<int32_t>;
using IntHoldList = GenerationHoldList<int32_t, false, true>;

struct IntHoldListTest : public testing::Test {
    IntHoldList h;
    IntHoldListTest() : h() {}
    void assert_reclaim(const IntVector& exp, Generation oldest_used_gen) {
        IntVector act;
        h.reclaim(oldest_used_gen, [&](int elem) { act.push_back(elem); });
        EXPECT_EQ(exp, act);
    }
    void assert_reclaim_all(const IntVector& exp) {
        IntVector act;
        h.reclaim_all([&](int elem) { act.push_back(elem); });
        EXPECT_EQ(exp, act);
    }
};

TEST_F(IntHoldListTest, reclaim_calls_callback_for_reclaimed_elements) {
    h.insert(3);
    h.assign_generation(Generation(1));
    h.insert(5);
    h.insert(7);
    h.assign_generation(Generation(2));

    assert_reclaim({}, Generation(1));
    assert_reclaim({3}, Generation(2));
    assert_reclaim({5, 7}, Generation(3));
}

TEST_F(IntHoldListTest, reclaim_all_calls_callback_for_all_elements) {
    h.insert(3);
    h.insert(5);
    h.assign_generation(Generation(2));
    assert_reclaim_all({3, 5});
    assert_reclaim_all({});
}

TEST_F(IntHoldListTest, memory_usage_covers_held_elements) {
    EXPECT_EQ(0u, h.get_memory_usage().usedBytes());
    h.insert(3);
    h.assign_generation(Generation(1));
    h.insert(5);
    h.insert(7);
    auto usage = h.get_memory_usage();
    // Two elements not yet assigned a generation, and one with a generation.
    EXPECT_LE(2 * sizeof(int32_t) + sizeof(int32_t) + sizeof(Generation), usage.usedBytes());
    EXPECT_LE(usage.usedBytes(), usage.allocatedBytes());
    assert_reclaim_all({3, 5, 7});
    EXPECT_EQ(0u, h.get_memory_usage().usedBytes());
}

TEST_F(IntHoldListTest, reclaim_all_includes_elements_not_yet_assigned_a_generation) {
    h.insert(3);
    h.assign_generation(Generation(2));
    h.insert(5);
    h.insert(7);
    assert_reclaim_all({3, 5, 7});
    assert_reclaim_all({});
}
