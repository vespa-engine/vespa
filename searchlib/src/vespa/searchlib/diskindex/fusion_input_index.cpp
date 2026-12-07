// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "fusion_input_index.h"

#include <vespa/searchlib/index/schemautil.h>
#include <vespa/vespalib/util/exceptions.h>

#include <format>

using search::index::SchemaUtil;
using vespalib::IllegalArgumentException;

namespace search::diskindex {

FusionInputIndex::FusionInputIndex(const std::string& path, uint32_t index, const SelectorArray& selector)
    : _path(path), _index(index), _selector(&selector), _schema(), _docIdMapping() {
}

FusionInputIndex::~FusionInputIndex() = default;

void FusionInputIndex::setup() {
    std::string fname = _path + "/schema.txt";
    if (!_schema.loadFromFile(fname)) {
        throw IllegalArgumentException(std::format("Failed loading schema {}", fname));
    }
    if (!SchemaUtil::validateSchema(_schema)) {
        throw IllegalArgumentException(std::format("Failed validating schema {}", fname));
    }
    if (!_docIdMapping.readDocIdLimit(_path)) {
        throw IllegalArgumentException(std::format("Cannot determine docIdLimit for old index \"{}\"", _path));
    }
    _docIdMapping.setup(_docIdMapping._docIdLimit, _selector, _index);
}

} // namespace search::diskindex
