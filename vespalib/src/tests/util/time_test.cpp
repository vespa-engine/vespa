// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/time.h>

#include <atomic>
#include <cinttypes>
#include <iostream>
#include <thread>

using namespace vespalib;

TEST(TimeTest, steady_time_is_compatible_with_steady_clock) {
    steady_time t = steady_clock::now();
    (void)t;
}

TEST(TimeTest, system_time_is_compatible_with_system_clock) {
    system_time t = system_clock::now();
    (void)t;
}

TEST(TimeTest, atomic_duration_is_lock_free) {
    static_assert(std::atomic<duration>::is_always_lock_free, "std::atomic<duration> should be atomic");
    static_assert(std::atomic<steady_time>::is_always_lock_free, "std::atomic<steady_time> should be atomic");
}

TEST(TimeTest, timer_can_measure_elapsed_time) {
    Timer timer;
    std::this_thread::sleep_for(10ms);
    auto elapsed = timer.elapsed();
    EXPECT_GE(elapsed, 10ms);
    fprintf(stderr, "sleep(10ms) took %" PRId64 " us\n", count_us(elapsed));
}

TEST(TimeTest, double_conversion_works_as_expected) {
    EXPECT_EQ(to_s(10ms), 0.010);
    EXPECT_EQ(10ms, from_s(0.010));
}

TEST(TimeTest, timeval_conversion_works_as_expected) {
    timeval tv1;
    tv1.tv_sec = 7;
    tv1.tv_usec = 342356;
    EXPECT_EQ(from_timeval(tv1), 7342356us);
    tv1.tv_sec = 7;
    tv1.tv_usec = 1342356;
    EXPECT_EQ(from_timeval(tv1), 8342356us);
}

TEST(TimeTest, unit_counting_works_as_expected) {
    auto d = 7s + 3ms + 5us + 7ns;
    EXPECT_EQ(count_ns(d), 7003005007);
    EXPECT_EQ(count_us(d), 7003005);
    EXPECT_EQ(count_ms(d), 7003);
    EXPECT_EQ(count_s(d), 7);
}

TEST(TimeTest, to_string_print_iso_time) {
    EXPECT_EQ("1970-01-01 00:00:00.000 UTC", to_string(system_time()));
    EXPECT_EQ("2019-12-20 02:47:35.768 UTC", to_string(system_time(1576810055768543us)));
}

TEST(TimeTest, utc_time_print_iso_time) {
    EXPECT_EQ("1970-01-01 00:00:00.000 UTC", std::format("{}", utc_time_fmt{system_time()}));
    EXPECT_EQ("2019-12-20 02:47:35.768 UTC", std::format("{}", utc_time_fmt{system_time(1576810055768543us)}));
}

TEST(TimeTest, conversion_of_max) {
    EXPECT_EQ(-9223372036.8547764, vespalib::to_s(vespalib::duration::min()));
    EXPECT_EQ(9223372036.8547764, vespalib::to_s(vespalib::duration::max()));
}

TEST(TimeTest, default_timer_frequency_is_1000_hz) {
    EXPECT_EQ(1000u, getVespaTimerHz());
}

TEST(TimeTest, timeout_is_relative_to_frequency) {
    EXPECT_EQ(1000u, getVespaTimerHz());

    EXPECT_EQ(1ms, adjustTimeoutByDetectedHz(1ms));
    EXPECT_EQ(20ms, adjustTimeoutByDetectedHz(20ms));

    EXPECT_EQ(1ms, adjustTimeoutByHz(1ms, 1000));
    EXPECT_EQ(10ms, adjustTimeoutByHz(1ms, 100));
    EXPECT_EQ(100ms, adjustTimeoutByHz(1ms, 10));

    EXPECT_EQ(20ms, adjustTimeoutByHz(20ms, 1000));
    EXPECT_EQ(200ms, adjustTimeoutByHz(20ms, 100));
    EXPECT_EQ(2000ms, adjustTimeoutByHz(20ms, 10));
}

TEST(TimeTest, print_limits) {
    std::cerr << "steady_time::min().time_since_epoch(): " << steady_time::min().time_since_epoch() << "\n";
    std::cerr << "steady_time::max().time_since_epoch(): " << steady_time::max().time_since_epoch() << "\n";
    std::cerr << "duration::min(): " << duration::min() << "\n";
    std::cerr << "duration::max(): " << duration::max() << "\n";
}

TEST(TimeTest, saturated_add_without_overflow) {
    steady_time time_10ms(10ms);
    steady_time time_20ms(20ms);
    EXPECT_EQ(saturated_add(time_10ms, 10ms), time_20ms);
    EXPECT_EQ(saturated_add(time_20ms, -10ms), time_10ms);
}

TEST(TimeTest, saturated_add_with_overflow) {
    steady_time future(1000000000s);
    steady_time past(-1000000000s);
    EXPECT_EQ(saturated_add(future, duration::max()), steady_time::max());
    EXPECT_EQ(saturated_add(past, duration::min()), steady_time::min());
}

TEST(TimeTest, gmtime_conversion_gives_same_answer) {
    for (time_t t = -123456789; t < (1L << 32); t += 12345) {
        struct tm expected;
        gmtime_r(&t, &expected);
        struct tm got;
        toGmtDateAndTime(t, got);
        EXPECT_EQ(expected.tm_sec, got.tm_sec);
        EXPECT_EQ(expected.tm_min, got.tm_min);
        EXPECT_EQ(expected.tm_hour, got.tm_hour);
        EXPECT_EQ(expected.tm_mday, got.tm_mday);
        EXPECT_EQ(expected.tm_mon, got.tm_mon);
        EXPECT_EQ(expected.tm_year, got.tm_year);
        EXPECT_EQ(expected.tm_wday, got.tm_wday);
        EXPECT_EQ(expected.tm_yday, got.tm_yday);
        EXPECT_EQ(expected.tm_isdst, got.tm_isdst);
        EXPECT_EQ(expected.tm_gmtoff, got.tm_gmtoff);
        EXPECT_EQ(std::string(expected.tm_zone), std::string(got.tm_zone));
    }
}
