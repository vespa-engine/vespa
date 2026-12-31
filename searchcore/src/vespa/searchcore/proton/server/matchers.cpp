// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "matchers.h"

#include <vespa/searchcore/proton/matching/matcher.h>
#include <vespa/searchlib/fef/onnx_models.h>
#include <vespa/searchlib/fef/ranking_expressions.h>
#include <vespa/vespalib/util/issue.h>

#include <vespa/vespalib/stllike/hash_map.hpp>

#include <format>

namespace proton {

using matching::Matcher;
using matching::MatchingStats;
using search::fef::OnnxModels;
using search::fef::RankingExpressions;

Matchers::Matchers(const std::atomic<vespalib::steady_time>& now_ref, matching::QueryLimiter& queryLimiter,
                   const matching::PostingListPrefetchSettings& prefetch_settings,
                   const search::fef::RankingAssetsRepo&        rankingAssetsRepo)
    : _rpmap(),
      _ranking_assets_repo(rankingAssetsRepo),
      _fallback(std::make_shared<Matcher>(search::index::Schema(), search::fef::Properties(), now_ref, queryLimiter,
                                          prefetch_settings, _ranking_assets_repo, -1)),
      _default() {
}

Matchers::~Matchers() = default;

void Matchers::add(const std::string& name, std::shared_ptr<Matcher> matcher) {
    if ((name == "default") || !_default) {
        _default = matcher;
    }
    _rpmap[name] = std::move(matcher);
}

MatchingStats Matchers::getStats() const {
    MatchingStats stats;
    for (const auto& entry : _rpmap) {
        stats.add(entry.second->getStats());
    }
    return stats;
}

MatchingStats Matchers::getStats(const std::string& name) const {
    auto it = _rpmap.find(name);
    return it != _rpmap.end() ? it->second->getStats() : MatchingStats();
}

std::shared_ptr<Matcher> Matchers::lookup(const std::string& name) const {
    auto found = _rpmap.find(name);
    if (found == _rpmap.end()) {
        if (_default) {
            vespalib::Issue::report(std::format("Failed to find rank-profile '{}'. Falling back to 'default'", name));
            return _default;
        } else {
            vespalib::Issue::report(
                std::format("Failed to find rank-profile '{}'. Most likely a configuration issue.", name));
            return _fallback;
        }
    }
    return found->second;
}

} // namespace proton
