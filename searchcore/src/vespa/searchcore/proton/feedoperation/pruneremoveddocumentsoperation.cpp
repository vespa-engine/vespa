// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "pruneremoveddocumentsoperation.h"

#include <vespa/check_require.h>
#include <vespa/vespalib/objects/nbostream.h>

#include <format>

#include <vespa/log/log.h>
LOG_SETUP(".proton.feedoperation.pruneremoveddocumentsoperation");

using document::DocumentTypeRepo;
using search::DocumentIdT;

namespace proton {

PruneRemovedDocumentsOperation::PruneRemovedDocumentsOperation()
    : RemoveDocumentsOperation(FeedOperation::PRUNE_REMOVED_DOCUMENTS), _subDbId(0) {
}

PruneRemovedDocumentsOperation::PruneRemovedDocumentsOperation(DocumentIdT docIdLimit, uint32_t subDbId)
    : RemoveDocumentsOperation(FeedOperation::PRUNE_REMOVED_DOCUMENTS), _subDbId(subDbId) {
    auto lidsToRemove = std::make_shared<LidVectorContext>(docIdLimit);
    setLidsToRemove(lidsToRemove);
}

void PruneRemovedDocumentsOperation::serialize(vespalib::nbostream& os) const {
    LOG(debug, "serialize(): %s", toString().c_str());
    os << _subDbId;
    CHECK(_lidsToRemoveMap.size() == 1);
    CHECK(_lidsToRemoveMap.begin()->first == _subDbId);
    serializeLidsToRemove(os);
}

void PruneRemovedDocumentsOperation::deserialize(vespalib::nbostream& is, const DocumentTypeRepo&) {
    is >> _subDbId;
    deserializeLidsToRemove(is);
}

std::string PruneRemovedDocumentsOperation::toString() const {
    LidVectorContext::SP lids = getLidsToRemove();
    return std::format("PruneRemovedDocuments(limitLid={}, subDbId={}, serialNum={})",
                       lids.get() ? lids->getDocIdLimit() : 0, _subDbId, getSerialNum());
}

} // namespace proton
