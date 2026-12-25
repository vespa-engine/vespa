// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "createbucketoperation.h"

#include <vespa/check_require.h>

#include <format>

using document::BucketId;
using document::DocumentTypeRepo;

namespace proton {

CreateBucketOperation::CreateBucketOperation() : FeedOperation(FeedOperation::CREATE_BUCKET), _bucketId() {
}

CreateBucketOperation::CreateBucketOperation(const BucketId& bucketId)
    : FeedOperation(FeedOperation::CREATE_BUCKET), _bucketId(bucketId) {
}

void CreateBucketOperation::serialize(vespalib::nbostream& os) const {
    CHECK(_bucketId.valid());
    os << _bucketId;
}

void CreateBucketOperation::deserialize(vespalib::nbostream& is, const DocumentTypeRepo&) {
    is >> _bucketId;
}

std::string CreateBucketOperation::toString() const {
    return std::format("CreateBucket({}, serialNum={})", _bucketId.toString(), getSerialNum());
}

} // namespace proton
