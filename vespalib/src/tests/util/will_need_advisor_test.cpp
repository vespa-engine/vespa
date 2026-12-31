// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/mmap_file_allocator.h>
#include <vespa/vespalib/util/size_literals.h>
#include <vespa/vespalib/util/will_need_advisor.h>

#include <sys/mman.h>
#include <unistd.h>

#include <cstring>

using vespalib::alloc::MmapFileAllocator;
using vespalib::alloc::PtrAndSize;
using vespalib::alloc::WillNeedAdvisor;
using Method = WillNeedAdvisor::Method;
using Range = WillNeedAdvisor::Range;
using Ranges = std::vector<Range>;

namespace {

constexpr size_t ps = 4096;

Ranges merged(Ranges ranges, size_t max_range_size = WillNeedAdvisor::default_max_range_size) {
    WillNeedAdvisor::merge_page_ranges(ranges, ps, max_range_size);
    return ranges;
}

const size_t page_size = getpagesize();

// File backed memory, as used by paged attributes. The allocator removes its directory when destroyed.
struct FileBackedMemory {
    MmapFileAllocator allocator;
    PtrAndSize        buf;
    explicit FileBackedMemory(size_t size) : allocator("will-need-advisor-dir"), buf(allocator.alloc(size)) {
        memset(buf.get(), 1, buf.size());
    }
    ~FileBackedMemory() { allocator.free(buf); }
    char* page(size_t idx) const { return static_cast<char*>(buf.get()) + idx * page_size; }
};

} // namespace

TEST(WillNeedAdvisorTest, empty_input_gives_no_ranges) {
    EXPECT_EQ(Ranges(), merged({}));
}

TEST(WillNeedAdvisorTest, ranges_are_widened_to_page_boundaries) {
    EXPECT_EQ(Ranges({{ps, 2 * ps}}), merged({{ps + 10, ps + 20}}));
    EXPECT_EQ(Ranges({{ps, 3 * ps}}), merged({{2 * ps - 1, 2 * ps + 1}}));
    EXPECT_EQ(Ranges({{ps, 2 * ps}}), merged({{ps, 2 * ps}}));
}

TEST(WillNeedAdvisorTest, ranges_are_sorted_and_overlapping_or_adjacent_ranges_are_merged) {
    EXPECT_EQ(Ranges({{0, ps}, {3 * ps, 5 * ps}, {10 * ps, 11 * ps}}),
              merged({{10 * ps + 5, 10 * ps + 6}, {4 * ps + 1, 4 * ps + 2}, {3 * ps + 100, 3 * ps + 200}, {7, 9}}));
    // adjacent pages are merged
    EXPECT_EQ(Ranges({{0, 3 * ps}}), merged({{2 * ps, 2 * ps + 1}, {0, 1}, {ps, ps + 1}}));
    // a range contained in another one
    EXPECT_EQ(Ranges({{0, 8 * ps}}), merged({{0, 8 * ps}, {2 * ps, 3 * ps}}));
}

TEST(WillNeedAdvisorTest, long_ranges_are_split_into_chunks) {
    EXPECT_EQ(Ranges({{0, 32 * ps}, {32 * ps, 64 * ps}, {64 * ps, 75 * ps}, {100 * ps, 101 * ps}}),
              merged({{0, 75 * ps}, {100 * ps, 100 * ps + 1}}));
    EXPECT_EQ(Ranges({{0, 2 * ps}, {2 * ps, 3 * ps}}), merged({{0, 3 * ps}}, 2 * ps + 100));
    // chunks are at least one page
    EXPECT_EQ(Ranges({{0, ps}, {ps, 2 * ps}}), merged({{0, 2 * ps}}, 10));
}

TEST(WillNeedAdvisorTest, max_range_size_can_be_set_per_range) {
    // the per range max size overrides the default
    EXPECT_EQ(Ranges({{0, 2 * ps}, {2 * ps, 3 * ps}, {10 * ps, 13 * ps}}),
              merged({{0, 3 * ps, 2 * ps}, {10 * ps, 13 * ps}}, 64 * ps));
    // merged ranges use the smallest max size
    EXPECT_EQ(Ranges({{0, ps}, {ps, 2 * ps}, {2 * ps, 3 * ps}, {3 * ps, 4 * ps}}),
              merged({{0, 2 * ps, 8 * ps}, {2 * ps, 4 * ps, ps}}, 64 * ps));
    // per range max size is rounded down to a page multiple, and is at least one page
    EXPECT_EQ(Ranges({{0, ps}, {ps, 2 * ps}}), merged({{0, 2 * ps, 100}}, 64 * ps));
    EXPECT_EQ(Ranges({{0, 2 * ps}, {2 * ps, 3 * ps}}), merged({{0, 3 * ps, 2 * ps + 100}}, 64 * ps));
}

TEST(WillNeedAdvisorTest, empty_ranges_are_ignored) {
    WillNeedAdvisor advisor;
    char            buf[16];
    advisor.add(nullptr, 100);
    advisor.add(buf, 0);
    EXPECT_TRUE(advisor.empty());
    auto result = advisor.advise();
    EXPECT_EQ(0u, result.ranges);
    EXPECT_EQ(0u, result.bytes);
    EXPECT_EQ(0u, result.syscalls);
}

TEST(WillNeedAdvisorTest, byte_budget_truncates_and_then_drops_ranges) {
    FileBackedMemory        mem(1_Mi);
    WillNeedAdvisor         advisor(64 * page_size);
    WillNeedAdvisor::Budget budget{0, 5 * page_size};
    advisor.add(mem.page(40) + 10, 1, 0, budget); // charged one page
    advisor.add(mem.page(20) + 10, 10 * page_size, 0, budget);
    advisor.add(mem.page(0), 1, 0, budget);
    auto addr = [&mem](size_t page) { return reinterpret_cast<uintptr_t>(mem.page(page)); };
    EXPECT_EQ(Ranges({{addr(40) + 10, addr(40) + 11}, {addr(20) + 10, addr(24)}}), advisor.ranges());
    auto result = advisor.advise(Method::PER_RANGE);
    EXPECT_EQ(2u, result.ranges);
    EXPECT_EQ(5 * page_size, result.bytes);
    // advise() starts a new budget
    advisor.add(mem.page(0), 1, 0, budget);
    EXPECT_EQ(1u, advisor.advise(Method::PER_RANGE).ranges);
    // a budget of less than one page allows nothing
    advisor.add(mem.page(0), 1, 0, WillNeedAdvisor::Budget{0, 100});
    EXPECT_TRUE(advisor.empty());
}

TEST(WillNeedAdvisorTest, range_budget_counts_chunks) {
    FileBackedMemory        mem(1_Mi);
    WillNeedAdvisor         advisor(64 * page_size);
    WillNeedAdvisor::Budget budget{4, 0};
    advisor.add(mem.page(100), 1, 4 * page_size, budget);              // 1 chunk
    advisor.add(mem.page(0), 7 * page_size, 4 * page_size, budget);    // 2 chunks
    advisor.add(mem.page(20), 100 * page_size, 4 * page_size, budget); // truncated to 1 chunk
    advisor.add(mem.page(200), 1, 4 * page_size, budget);              // dropped
    EXPECT_EQ(3u, advisor.ranges().size());
    auto result = advisor.advise(Method::PER_RANGE);
    EXPECT_EQ(4u, result.ranges);
    EXPECT_EQ(12 * page_size, result.bytes);
}

TEST(WillNeedAdvisorTest, file_backed_memory_can_be_advised_per_range) {
    FileBackedMemory mem(1_Mi);
    WillNeedAdvisor  advisor;
    advisor.add(mem.page(10) + 3, 100);
    advisor.add(mem.page(11), 1);
    advisor.add(mem.page(100), 2 * page_size);
    auto result = advisor.advise(Method::PER_RANGE);
    EXPECT_EQ(2u, result.ranges);
    EXPECT_EQ(4 * page_size, result.bytes);
    EXPECT_EQ(2u, result.syscalls);
    EXPECT_TRUE(advisor.empty());
    // advising again is a no-op
    result = advisor.advise();
    EXPECT_EQ(0u, result.ranges);
}

TEST(WillNeedAdvisorTest, file_backed_memory_can_be_advised_batched) {
    FileBackedMemory mem(1_Mi);
    WillNeedAdvisor  advisor;
    for (size_t i = 0; i < 10; ++i) {
        advisor.add(mem.page(10 * i + 5), 10);
    }
    auto result = advisor.advise(Method::BATCHED);
    EXPECT_EQ(10u, result.ranges);
    EXPECT_EQ(10 * page_size, result.bytes);
    if (WillNeedAdvisor::batching_disabled()) {
        fprintf(stderr, "process_madvise is not usable here, fell back to madvise per range\n");
        EXPECT_LE(10u, result.syscalls);
    } else {
        EXPECT_EQ(1u, result.syscalls);
    }
}

TEST(WillNeedAdvisorTest, failing_ranges_are_not_counted) {
    FileBackedMemory mem(1_Mi);
    // reserve and release an address range, so it is (very likely) unmapped
    void* hole = mmap(nullptr, 4 * page_size, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    ASSERT_NE(MAP_FAILED, hole);
    ASSERT_EQ(0, munmap(hole, 4 * page_size));
    for (auto method : {Method::PER_RANGE, Method::BATCHED}) {
        bool            batching_was_disabled = WillNeedAdvisor::batching_disabled();
        WillNeedAdvisor advisor;
        advisor.add(mem.page(1), 1);
        advisor.add(hole, 1);
        advisor.add(mem.page(3), 1);
        auto result = advisor.advise(method);
        EXPECT_EQ(2u, result.ranges);
        EXPECT_EQ(2 * page_size, result.bytes);
        // a failing range must not disable batching for the process
        EXPECT_EQ(batching_was_disabled, WillNeedAdvisor::batching_disabled());
    }
}

TEST(WillNeedAdvisorTest, batching_continues_after_failing_ranges) {
    FileBackedMemory mem(1_Mi);
    void*            hole = mmap(nullptr, 8 * page_size, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    ASSERT_NE(MAP_FAILED, hole);
    ASSERT_EQ(0, munmap(hole, 8 * page_size));
    // The ranges are advised in address order, so place the unmapped ranges between the mapped ones.
    std::vector<const char*> good;
    for (size_t i = 0; i < 20; ++i) {
        good.push_back(mem.page(2 * i));
    }
    std::vector<const char*> bad = {static_cast<const char*>(hole), static_cast<const char*>(hole) + 2 * page_size,
                                    static_cast<const char*>(hole) + 4 * page_size};
    WillNeedAdvisor          advisor;
    for (const char* ptr : good) {
        advisor.add(ptr, 1);
    }
    for (const char* ptr : bad) {
        advisor.add(ptr, 1);
    }
    auto result = advisor.advise(Method::BATCHED);
    EXPECT_EQ(good.size(), result.ranges);
    EXPECT_EQ(good.size() * page_size, result.bytes);
    if (WillNeedAdvisor::batching_disabled()) {
        fprintf(stderr, "process_madvise is not usable here, fell back to madvise per range\n");
    } else {
        // One call per failing range, and at most one more for the ranges after the last failing one.
        EXPECT_LE(bad.size(), result.syscalls);
        EXPECT_GE(bad.size() + 1, result.syscalls);
    }
}

TEST(WillNeedAdvisorTest, many_failing_ranges_are_left_to_madvise_per_range) {
    FileBackedMemory mem(1_Mi);
    constexpr size_t num_bad = 20;
    void*            hole = mmap(nullptr, 2 * num_bad * page_size, PROT_READ, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    ASSERT_NE(MAP_FAILED, hole);
    ASSERT_EQ(0, munmap(hole, 2 * num_bad * page_size));
    WillNeedAdvisor advisor;
    for (size_t i = 0; i < 10; ++i) {
        advisor.add(mem.page(2 * i), 1);
    }
    for (size_t i = 0; i < num_bad; ++i) {
        advisor.add(static_cast<const char*>(hole) + 2 * i * page_size, 1);
    }
    auto result = advisor.advise(Method::BATCHED);
    EXPECT_EQ(10u, result.ranges);
    EXPECT_EQ(10 * page_size, result.bytes);
    // bounded: never more than one call per range, plus the batched attempts given up on
    EXPECT_GE(10 + num_bad + 10, result.syscalls);
}

TEST(WillNeedAdvisorTest, max_range_size_can_be_set) {
    FileBackedMemory mem(1_Mi);
    {
        WillNeedAdvisor advisor(4 * page_size);
        advisor.add(mem.page(0), 10 * page_size);
        auto result = advisor.advise(Method::PER_RANGE);
        EXPECT_EQ(3u, result.ranges);
        EXPECT_EQ(10 * page_size, result.bytes);
    }
    {
        WillNeedAdvisor advisor(64 * page_size);
        advisor.add(mem.page(0), 10 * page_size);
        auto result = advisor.advise(Method::PER_RANGE);
        EXPECT_EQ(1u, result.ranges);
        EXPECT_EQ(10 * page_size, result.bytes);
    }
}

TEST(WillNeedAdvisorTest, max_range_size_can_be_set_when_adding) {
    FileBackedMemory mem(1_Mi);
    WillNeedAdvisor  advisor(64 * page_size);
    advisor.add(mem.page(0), 10 * page_size, 4 * page_size);
    advisor.add(mem.page(20), 10 * page_size);
    auto result = advisor.advise(Method::PER_RANGE);
    EXPECT_EQ(4u, result.ranges);
    EXPECT_EQ(20 * page_size, result.bytes);
}

TEST(WillNeedAdvisorTest, device_read_limits_for_path_are_sane) {
    for (const char* path : {".", "/", "will-need-advisor-dir/does/not/exist/yet", ""}) {
        auto limits = WillNeedAdvisor::device_read_limits_for_path(path);
        fprintf(stderr, "device read limits for '%s': read_ahead=%zu max_io=%zu\n", path, limits.read_ahead,
                limits.max_io);
        EXPECT_LE(page_size, limits.read_ahead);
        EXPECT_LE(page_size, limits.max_io);
        EXPECT_EQ(limits.max_will_need(), WillNeedAdvisor::max_range_size_for_path(path));
    }
}

TEST(WillNeedAdvisorTest, max_range_size_for_path_is_sane) {
    for (const char* path : {".", "/", "will-need-advisor-dir/does/not/exist/yet", ""}) {
        size_t size = WillNeedAdvisor::max_range_size_for_path(path);
        fprintf(stderr, "max range size for '%s': %zu\n", path, size);
        EXPECT_LE(page_size, size);
    }
    // the path does not exist yet: the device of the closest existing parent directory is used
    EXPECT_EQ(WillNeedAdvisor::max_range_size_for_path("."),
              WillNeedAdvisor::max_range_size_for_path("will-need-advisor-dir/does/not/exist/yet"));
}
