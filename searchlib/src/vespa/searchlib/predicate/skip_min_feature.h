// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <vespa/vespalib/util/vespa_dll_local.h>

#include <memory>
#include <span>

namespace search::predicate {

/**
 * Helper for PredicateSearch to skip docs that has less features than  minFeature.
 */
class SkipMinFeature {
public:
    using UP = std::unique_ptr<SkipMinFeature>;

    // The K in the Wang et. al. paper "Indexing Boolean Expressions".
    using FeatureCounts = std::span<const uint8_t>;

    virtual ~SkipMinFeature() = default;
    VESPA_DLL_LOCAL virtual uint32_t next() = 0;
    static SkipMinFeature::UP create(const uint8_t* min_feature, FeatureCounts feature_counts);
};

}
