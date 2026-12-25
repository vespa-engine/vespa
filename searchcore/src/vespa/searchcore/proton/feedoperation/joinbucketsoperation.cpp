// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "joinbucketsoperation.h"

#include <vespa/check_require.h>

#include <format>

using document::BucketId;
using document::DocumentTypeRepo;

namespace proton {

JoinBucketsOperation::JoinBucketsOperation()
    : FeedOperation(FeedOperation::JOIN_BUCKETS), _source1(), _source2(), _target() {
}

JoinBucketsOperation::JoinBucketsOperation(const document::BucketId& source1, const document::BucketId& source2,
                                           const document::BucketId& target)
    : FeedOperation(FeedOperation::JOIN_BUCKETS), _source1(source1), _source2(source2), _target(target) {
}

void JoinBucketsOperation::serialize(vespalib::nbostream& os) const {
    {
        CHECK(_source1.valid() || _source2.valid());
        CHECK(_target.valid());
        if (_source1.valid()) {
            CHECK(_source1.getUsedBits() > _target.getUsedBits());
            CHECK(_target.contains(_source1));
        }
        if (_source2.valid()) {
            CHECK(_source2.getUsedBits() > _target.getUsedBits());
            CHECK(_target.contains(_source2));
        }
    }
    os << _source1;
    os << _source2;
    os << _target;
}

void JoinBucketsOperation::deserialize(vespalib::nbostream& is, const DocumentTypeRepo&) {
    is >> _source1;
    is >> _source2;
    is >> _target;
}

std::string JoinBucketsOperation::toString() const {
    return std::format("JoinBuckets(source1={}, source2={}, target={}, serialNum={})", _source1.toString(),
                       _source2.toString(), _target.toString(), getSerialNum());
}

} // namespace proton
