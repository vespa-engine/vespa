# Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
vespa_add_executable(searchlib_mmap_prefetch_benchmark_app TEST
    SOURCES
    mmap_prefetch_benchmark.cpp
    DEPENDS
    vespa_searchlib
    searchlib_test
)
# Note: this is a benchmark, not a unit test, so the vespa_add_test() command is not specified.
