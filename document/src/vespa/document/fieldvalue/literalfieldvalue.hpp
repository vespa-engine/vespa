// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
#pragma once

#include "literalfieldvalue.h"

#include <vespa/vespalib/util/exceptions.h>

#include <format>

namespace document {

template <typename SubClass, int dataType>
const DataType* LiteralFieldValue<SubClass, dataType>::getDataType() const {
    switch (dataType) {
    case DataType::T_URI:
        return DataType::URI;
    case DataType::T_STRING:
        return DataType::STRING;
    case DataType::T_RAW:
        return DataType::RAW;
    default:
        throw vespalib::IllegalStateException(std::format("Illegal literal type id {}", dataType), VESPA_STRLOC_F);
    }
}

} // namespace document
