// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "serialized_tensor_posting_attribute.h"

#include "serialized_tensor_ref.h"
#include "tensor_posting_attribute.hpp"

#include <vespa/vespalib/util/typify.h>

using vespalib::typify_invoke;
using vespalib::datastore::EntryRef;
using vespalib::eval::TypifyCellType;

namespace search::tensor {

template class TensorPostingAttribute<SerializedFastValueAttribute>;

namespace {

struct CollectLabels {
    template <typename CT>
    static void invoke(const SerializedTensorRef&                                  tensor,
                       std::vector<SerializedTensorPostingAttribute::LabelWeight>& labels) {
        const auto& vectors = tensor.get_vectors();
        auto        all_labels = tensor.get_labels();
        // exactly one mapped dimension and no indexed dimensions: one label and one cell per subspace
        uint32_t subspaces = vectors.subspaces();
        labels.reserve(labels.size() + subspaces);
        for (uint32_t subspace = 0; subspace < subspaces; ++subspace) {
            auto cell = vectors.cells(subspace).typify<CT>()[0];
            labels.emplace_back(all_labels[subspace], SerializedTensorPostingAttribute::to_posting_weight(cell));
        }
    }
};

} // namespace

SerializedTensorPostingAttribute::SerializedTensorPostingAttribute(std::string_view baseFileName, const Config& cfg)
    : TensorPostingAttribute<SerializedFastValueAttribute>(baseFileName, cfg) {
}

SerializedTensorPostingAttribute::~SerializedTensorPostingAttribute() = default;

void SerializedTensorPostingAttribute::collect_labels(EntryRef ref, std::vector<LabelWeight>& labels) const {
    auto tensor = _tensorBufferStore.get_serialized_tensor_ref(ref);
    typify_invoke<1, TypifyCellType, CollectLabels>(tensor.get_vectors().cells(0).type, tensor, labels);
}

} // namespace search::tensor
