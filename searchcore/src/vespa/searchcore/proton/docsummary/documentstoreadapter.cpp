// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "documentstoreadapter.h"

#include <vespa/document/fieldvalue/document.h>
#include <vespa/document/fieldvalue/stringfieldvalue.h>
#include <vespa/document/fieldvalue/tensorfieldvalue.h>
#include <vespa/eval/eval/value_codec.h>
#include <vespa/searchsummary/docsummary/docsum_store_document.h>
#include <vespa/vespalib/objects/nbostream.h>

#include <vespa/log/logf.h>
LOG_SETUP(".proton.docsummary.documentstoreadapter");

using namespace document;
using namespace search::docsummary;

namespace proton {

DocumentStoreAdapter::DocumentStoreAdapter(const search::IDocumentStore& docStore, const DocumentTypeRepo& repo)
    : _docStore(docStore), _repo(repo) {
}

DocumentStoreAdapter::~DocumentStoreAdapter() = default;

std::unique_ptr<const IDocsumStoreDocument> DocumentStoreAdapter::get_document(uint32_t docId) {
    auto document = _docStore.read(docId, _repo);
    if (!document) {
        LOGF(debug, "Did not find summary document for docId {}. Returning empty docsum", docId);
        return {};
    }
    LOGF(spam, "getMappedDocSum({}): document={{\n{}\n}}", docId, document->toString(true));
    return std::make_unique<DocsumStoreDocument>(std::move(document));
}

} // namespace proton
