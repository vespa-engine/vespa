// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "tensor_factory_blueprint.h"

#include <vespa/eval/eval/function.h>

#include <vespa/log/logf.h>
LOG_SETUP(".features.tensor_factory_blueprint");

using namespace search::fef;
using vespalib::eval::Function;

namespace search {
namespace features {

std::string TensorFactoryBlueprint::ATTRIBUTE_SOURCE = "attribute";
std::string TensorFactoryBlueprint::QUERY_SOURCE = "query";

bool TensorFactoryBlueprint::extractSource(const std::string& source) {
    std::string error;
    bool        unwrapOk = Function::unwrap(source, _sourceType, _sourceParam, error);
    if (!unwrapOk) {
        LOGF(error, "Failed to extract source param: '{}'", error);
        return false;
    }
    if (_sourceType != ATTRIBUTE_SOURCE && _sourceType != QUERY_SOURCE) {
        LOGF(error, "Expected source type '{}' or '{}', but it was '{}'", ATTRIBUTE_SOURCE, QUERY_SOURCE,
             _sourceType);
        return false;
    }
    return true;
}

TensorFactoryBlueprint::TensorFactoryBlueprint(const std::string& baseName)
    : Blueprint(baseName),
      _sourceType(),
      _sourceParam(),
      _dimension("0"), // default dimension is set to the source param if not specified.
      _valueType(vespalib::eval::ValueType::error_type()) {
}

TensorFactoryBlueprint::~TensorFactoryBlueprint() {
}

} // namespace features
} // namespace search
