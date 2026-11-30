// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "hnsw_index_type.h"

#include <vespa/vespalib/net/http/state_explorer.h>

namespace search::tensor {

template <HnswIndexType type> class HnswIndex;

/**
 * Class used to explore the state of an hnsw index.
 */
template <HnswIndexType type> class HnswIndexExplorer : public vespalib::StateExplorer {
    const HnswIndex<type>& _index;

public:
    HnswIndexExplorer(const HnswIndex<type>& index);
    ~HnswIndexExplorer() override;

    // Implements vespalib::StateExplorer
    void get_state(const vespalib::slime::Inserter& inserter, bool full) const override;
    std::vector<std::string> get_children_names() const override;
    std::unique_ptr<StateExplorer> get_child(std::string_view name) const override;
};

/**
 * Class used to outsource the histograms from the actual HnswHistogramExplorer.
 * Histogram computation is expensive. Outsourcing it allows to request basic tensor information
 * without having to perform it.
 */
template <HnswIndexType type> class HnswHistogramExplorer : public vespalib::StateExplorer {
    const HnswIndex<type>& _index;

public:
    HnswHistogramExplorer(const HnswIndex<type>& index);
    ~HnswHistogramExplorer() override;

    // Implements vespalib::StateExplorer
    void get_state(const vespalib::slime::Inserter& inserter, bool full) const override;
    std::vector<std::string> get_children_names() const override;
    std::unique_ptr<StateExplorer> get_child(std::string_view name) const override;
};

/**
 * Class used to outsource the reachability analysis from the actual HnswReachabilityExplorer.
 * Reachability analysis is expensive. Outsourcing it allows to request basic tensor information
 * without having to perform the reachability analysis.
 */
template <HnswIndexType type> class HnswReachabilityExplorer : public vespalib::StateExplorer {
    const HnswIndex<type>& _index;

public:
    HnswReachabilityExplorer(const HnswIndex<type>& index);
    ~HnswReachabilityExplorer() override;

    // Implements vespalib::StateExplorer
    void get_state(const vespalib::slime::Inserter& inserter, bool full) const override;
    std::vector<std::string> get_children_names() const override;
    std::unique_ptr<StateExplorer> get_child(std::string_view name) const override;
};

} // namespace search::tensor
