// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "lid_space_compaction_handler.h"

#include "document_scan_iterator.h"
#include "ifeedview.h"
#include "maintenancedocumentsubdb.h"

#include <vespa/check_require.h>
#include <vespa/document/fieldvalue/document.h>
#include <vespa/searchcore/proton/documentmetastore/operation_listener.h>
#include <vespa/searchcore/proton/feedoperation/compact_lid_space_operation.h>
#include <vespa/searchcore/proton/feedoperation/moveoperation.h>
#include <vespa/vespalib/util/idestructorcallback.h>

using document::BucketId;
using document::Document;
using search::CommitParam;
using search::DocumentMetadata;
using search::LidUsageStats;
using storage::spi::Timestamp;
using vespalib::IDestructorCallback;

namespace proton {

LidSpaceCompactionHandler::LidSpaceCompactionHandler(const MaintenanceDocumentSubDB& subDb,
                                                     const std::string&              docTypeName)
    : _subDb(subDb), _docTypeName(docTypeName) {
}

LidSpaceCompactionHandler::~LidSpaceCompactionHandler() = default;

std::string LidSpaceCompactionHandler::getName() const {
    return _docTypeName + "." + _subDb.name();
}

uint32_t LidSpaceCompactionHandler::getSubDbId() const {
    return _subDb.sub_db_id();
}

void LidSpaceCompactionHandler::set_operation_listener(documentmetastore::OperationListener::SP op_listener) {
    return _subDb.meta_store()->set_operation_listener(std::move(op_listener));
}

LidUsageStats LidSpaceCompactionHandler::getLidStatus() const {
    return _subDb.meta_store()->getLidUsageStats();
}

IDocumentScanIterator::UP LidSpaceCompactionHandler::getIterator() const {
    return std::make_unique<DocumentScanIterator>(*_subDb.meta_store());
}

DocumentMetadata LidSpaceCompactionHandler::getMetadata(uint32_t lid) const {
    if (_subDb.meta_store()->validLid(lid)) {
        const RawDocumentMetadata& metadata = _subDb.meta_store()->getRawMetadata(lid);
        return DocumentMetadata(lid, metadata.getTimestamp(), metadata.getBucketId(), metadata.getGid());
    }
    return DocumentMetadata();
}

MoveOperation::UP LidSpaceCompactionHandler::createMoveOperation(const search::DocumentMetadata& document,
                                                                 uint32_t                        moveToLid) const {
    const uint32_t moveFromLid = document.lid;
    if (_subDb.lidNeedsCommit(moveFromLid)) {
        return MoveOperation::UP();
    }
    // Do not populate the summary cache: the document is about to move to another lid, so
    // pulling it into the cache under moveFromLid would only evict genuinely hot entries.
    auto doc = _subDb.retriever()->getFullDocument(moveFromLid, false);
    auto op = std::make_unique<MoveOperation>(document.bucketId, storage::spi::Timestamp(document.timestamp),
                                              std::move(doc), DbDocumentId(_subDb.sub_db_id(), moveFromLid),
                                              _subDb.sub_db_id());
    op->setTargetLid(moveToLid);
    return op;
}

void LidSpaceCompactionHandler::handleMove(const MoveOperation& op, IDestructorCallback::SP doneCtx) {
    _subDb.feed_view()->handleMove(op, std::move(doneCtx));
}

void LidSpaceCompactionHandler::handleCompactLidSpace(const CompactLidSpaceOperation&      op,
                                                      std::shared_ptr<IDestructorCallback> compact_done_context) {
    CHECK(_subDb.sub_db_id() == op.getSubDbId());
    _subDb.feed_view()->handleCompactLidSpace(op, compact_done_context);
    _subDb.feed_view()->forceCommit(CommitParam(op.getSerialNum(), CommitParam::UpdateStats::SKIP),
                                    std::move(compact_done_context));
}

} // namespace proton
