// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "userdocumentsbuilder.h"

#include <format>

namespace proton::test {

UserDocumentsBuilder::UserDocumentsBuilder() : _builder(), _docs() {
}

UserDocumentsBuilder::~UserDocumentsBuilder() = default;

UserDocumentsBuilder& UserDocumentsBuilder::createDoc(uint32_t userId, search::DocumentIdT lid) {
    auto                   docId = std::format("id:test:searchdocument:n={}:{}", userId, lid);
    document::Document::SP doc(_builder.make_document(docId));
    _docs.addDoc(userId, Document(doc, lid, storage::spi::Timestamp(lid)));
    return *this;
}

UserDocumentsBuilder& UserDocumentsBuilder::createDocs(uint32_t userId, search::DocumentIdT begin,
                                                       search::DocumentIdT end) {
    for (search::DocumentIdT lid = begin; lid < end; ++lid) {
        createDoc(userId, lid);
    }
    return *this;
}

} // namespace proton::test
