// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "direct_tensor_posting_attribute.h"

#include "tensor_posting_attribute.hpp"

#include <vespa/eval/eval/value.h>
#include <vespa/vespalib/util/typify.h>

using vespalib::string_id;
using vespalib::typify_invoke;
using vespalib::datastore::EntryRef;
using vespalib::eval::TypedCells;
using vespalib::eval::TypifyCellType;

namespace search::tensor {

template class TensorPostingAttribute<DirectTensorAttribute>;

namespace {

struct CollectLabels {
    template <typename CT>
    static void invoke(TypedCells cells, const vespalib::eval::Value::Index& index,
                       std::vector<DirectTensorPostingAttribute::LabelWeight>& labels) {
        auto src = cells.typify<CT>();
        labels.reserve(labels.size() + index.size());
        auto view = index.create_view({});
        view->lookup({});
        string_id        label;
        string_id* const addr[1] = {&label};
        size_t           subspace = 0;
        while (view->next_result(addr, subspace)) {
            labels.emplace_back(label, DirectTensorPostingAttribute::to_posting_weight(src[subspace]));
        }
    }
};

} // namespace

DirectTensorPostingAttribute::DirectTensorPostingAttribute(std::string_view baseFileName, const Config& cfg)
    : TensorPostingAttribute<DirectTensorAttribute>(baseFileName, cfg) {
}

DirectTensorPostingAttribute::~DirectTensorPostingAttribute() = default;

void DirectTensorPostingAttribute::collect_labels(EntryRef ref, std::vector<LabelWeight>& labels) const {
    const auto* tensor = _direct_store.get_tensor_ptr(ref);
    if (tensor == nullptr) {
        return;
    }
    auto cells = tensor->cells();
    typify_invoke<1, TypifyCellType, CollectLabels>(cells.type, cells, tensor->index(), labels);
}

} // namespace search::tensor
