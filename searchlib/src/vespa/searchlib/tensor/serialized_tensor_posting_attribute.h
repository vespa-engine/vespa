// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "serialized_fast_value_attribute.h"
#include "tensor_posting_attribute.h"

namespace search::tensor {

/**
 * Tensor attribute storing serialized tensors (like SerializedFastValueAttribute),
 * that also keeps a dictionary of all tensor labels with a posting list per label.
 * See TensorPostingAttribute for details.
 */
class SerializedTensorPostingAttribute : public TensorPostingAttribute<SerializedFastValueAttribute> {
protected:
    void collect_labels(EntryRef ref, std::vector<LabelWeight>& labels) const override;

public:
    SerializedTensorPostingAttribute(std::string_view baseFileName, const Config& cfg);
    ~SerializedTensorPostingAttribute() override;
};

extern template class TensorPostingAttribute<SerializedFastValueAttribute>;

} // namespace search::tensor
