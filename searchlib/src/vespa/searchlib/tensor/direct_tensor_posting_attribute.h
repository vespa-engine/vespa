// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "direct_tensor_attribute.h"
#include "tensor_posting_attribute.h"

namespace search::tensor {

/**
 * Tensor attribute storing full tensors (like DirectTensorAttribute), that also
 * keeps a dictionary of all tensor labels with a posting list per label.
 * See TensorPostingAttribute for details.
 */
class DirectTensorPostingAttribute : public TensorPostingAttribute<DirectTensorAttribute> {
protected:
    void collect_labels(EntryRef ref, std::vector<LabelWeight>& labels) const override;

public:
    DirectTensorPostingAttribute(std::string_view baseFileName, const Config& cfg);
    ~DirectTensorPostingAttribute() override;
};

extern template class TensorPostingAttribute<DirectTensorAttribute>;

} // namespace search::tensor
