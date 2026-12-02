// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "distance_calculator.h"

#include "distance_function_factory.h"
#include "nearest_neighbor_index.h"

#include <vespa/check_require.h>
#include <vespa/eval/eval/fast_value.h>
#include <vespa/searchcommon/attribute/iattributevector.h>
#include <vespa/vespalib/util/exceptions.h>
#include <vespa/vespalib/util/stringfmt.h>

using vespalib::IllegalArgumentException;
using vespalib::make_string;
using vespalib::eval::CellType;
using vespalib::eval::FastValueBuilderFactory;
using vespalib::eval::TypedCells;
using vespalib::eval::Value;
using vespalib::eval::ValueType;

namespace search::tensor {

DistanceCalculator::DistanceCalculator(const tensor::ITensorAttribute& attr_tensor,
                                       const vespalib::eval::Value& query_tensor_in, const bool quantize_query_tensor)
    : _attr_tensor(attr_tensor), _query_tensor(&query_tensor_in), _dist_fun(), _distances_computed(0) {
    auto* nns_index = _attr_tensor.nearest_neighbor_index();
    auto& dff = nns_index ? nns_index->distance_function_factory() : attr_tensor.distance_function_factory();
    if (!quantize_query_tensor) {
        _dist_fun = dff.for_query_vector(query_tensor_in.cells());
    } else {
        _dist_fun = dff.for_query_vector_with_quantization(query_tensor_in.cells());
    }
    CHECK(_dist_fun);
}

DistanceCalculator::~DistanceCalculator() = default;

namespace {

bool supported_tensor_type(const vespalib::eval::ValueType& type) {
    if (type.is_dense() && type.dimensions().size() == 1) {
        return true;
    }
    if (type.is_mixed() && type.count_indexed_dimensions() == 1 && type.count_mapped_dimensions() >= 1) {
        return true;
    }
    return false;
}

bool is_compatible(const vespalib::eval::ValueType& lhs, const vespalib::eval::ValueType& rhs) {
    return (lhs.indexed_dimensions() == rhs.indexed_dimensions());
}

} // namespace

std::unique_ptr<DistanceCalculator>
DistanceCalculator::make_with_validation(const search::attribute::IAttributeVector& attr,
                                         const vespalib::eval::Value&               query_tensor_in,
                                         const bool                                 quantize_query_tensor) {
    const ITensorAttribute* attr_tensor = attr.asTensorAttribute();
    if (attr_tensor == nullptr) {
        throw IllegalArgumentException("Attribute is not a tensor");
    }
    const auto& at_type = attr_tensor->unquantized_tensor_type();
    if (!supported_tensor_type(at_type)) {
        throw IllegalArgumentException(
            make_string("Attribute tensor type (%s) is not supported", at_type.to_spec().c_str()));
    }
    const auto& qt_type = query_tensor_in.type();
    if (!qt_type.is_dense()) {
        throw IllegalArgumentException(
            make_string("Query tensor type (%s) is not a dense tensor", qt_type.to_spec().c_str()));
    }
    if (!is_compatible(at_type, qt_type)) {
        throw IllegalArgumentException(
            make_string("Attribute tensor type (%s) and query tensor type (%s) are not compatible",
                        at_type.to_spec().c_str(), qt_type.to_spec().c_str()));
    }
    return std::make_unique<DistanceCalculator>(*attr_tensor, query_tensor_in, quantize_query_tensor);
}

} // namespace search::tensor
