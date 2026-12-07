# Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
vespa_add_executable(vespalib_hwaccelerated_test_app TEST
    SOURCES
    centroid_test.cpp
    unroller_test.cpp
    hwaccelerated_test.cpp
    DEPENDS
    vespalib
    vespa_hwaccelerated
    GTest::gtest
)
if(VALGRIND_UNIT_TESTS)
    # Valgrind makes this test program slow, so split its checks across parallel processes.
    set(TOTAL_SHARDS 4)
    math(EXPR MAX_SHARD_INDEX "${TOTAL_SHARDS} - 1")
    foreach(SHARD_INDEX RANGE ${MAX_SHARD_INDEX})
        vespa_add_test(
            NAME vespalib_hwaccelerated_test_app_shard_${SHARD_INDEX}
            COMMAND vespalib_hwaccelerated_test_app
            ENVIRONMENT "GTEST_SHARD_INDEX=${SHARD_INDEX};GTEST_TOTAL_SHARDS=${TOTAL_SHARDS}"
            # A high scheduling cost helps CTest start these slow jobs early.
            COST 150
        )
    endforeach()
else()
    vespa_add_test(NAME vespalib_hwaccelerated_test_app COMMAND vespalib_hwaccelerated_test_app)
endif()

vespa_add_executable(vespalib_hwaccelerated_bench_app
    SOURCES
    hwaccelerated_bench.cpp
    DEPENDS
    vespalib
    vespa_hwaccelerated
)
vespa_add_target_external_dependency(vespalib_hwaccelerated_bench_app benchmark)
