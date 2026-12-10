// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "elementwise_utils.h"

#include <vespa/eval/eval/value_type_spec.h>
#include <vespa/searchlib/fef/featurenamebuilder.h>

#include <format>
#include <memory>

namespace search::features {

using fef::FeatureNameBuilder;
using vespalib::eval::CellType;
using vespalib::eval::ValueType;

std::string ElementwiseUtils::_elementwise_feature_base_name = "elementwise";

std::string ElementwiseUtils::feature_name(const std::string&        nested_feature_base_name,
                                           const fef::ParameterList& params) {
    FeatureNameBuilder builder;
    builder.baseName(_elementwise_feature_base_name);
    builder.parameter(nested_feature_name(nested_feature_base_name, params));
    size_t num_params = params.size();
    size_t offset = num_params - extra_params;
    for (size_t param_idx = offset; param_idx < num_params; ++param_idx) {
        builder.parameter(params[param_idx].getValue());
    }
    return builder.buildName();
}

std::string ElementwiseUtils::nested_feature_name(const std::string&        nested_feature_base_name,
                                                  const fef::ParameterList& params) {
    FeatureNameBuilder builder;
    builder.baseName(nested_feature_base_name);
    size_t num_params = params.size();
    for (size_t param_idx = 0; param_idx + extra_params < num_params; ++param_idx) {
        builder.parameter(params[param_idx].getValue());
    }
    return builder.buildName();
}

std::optional<std::string> ElementwiseUtils::build_output_tensor_type(ValueType&         output_tensor_type,
                                                                      const std::string& dimension_name,
                                                                      const std::string& cell_type_name) {
    auto cell_type = vespalib::eval::value_type::cell_type_from_name(cell_type_name);
    if (!cell_type.has_value()) {
        return std::format("'{}' is not a valid tensor cell type", cell_type_name);
    }
    output_tensor_type = ValueType::make_type(cell_type.value(), {{dimension_name}});
    if (output_tensor_type.is_error()) {
        return std::format("'{}' is not a valid tensor dimension name", dimension_name);
    }
    return std::nullopt;
}

} // namespace search::features
