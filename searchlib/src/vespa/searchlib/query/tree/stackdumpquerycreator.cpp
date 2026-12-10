// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "stackdumpquerycreator.h"

#include <vespa/vespalib/objects/hexdump.h>

#include <format>

#include <vespa/log/log.h>
LOG_SETUP(".searchlib.query.tree.stackdumpquerycreator");

using vespalib::Issue;

namespace search::query {

void StackDumpQueryCreatorHelper::populateMultiTerm(QueryStackIterator& queryStack, QueryBuilderBase& builder,
                                                    MultiTerm& mt) {
    uint32_t added(0);
    for (added = 0; (added < mt.getNumTerms()) && queryStack.next(); added++) {
        ParseItem::ItemType type = queryStack.getType();
        switch (type) {
        case ParseItem::ITEM_PURE_WEIGHTED_LONG:
            mt.addTerm(queryStack.getIntegerTerm(), queryStack.GetWeight());
            break;
        case ParseItem::ITEM_PURE_WEIGHTED_STRING:
            mt.addTerm(queryStack.getTerm(), queryStack.GetWeight());
            break;
        default:
            builder.reportError(std::format("Got unexpected node {} for multiterm node at child term {}",
                                            static_cast<int32_t>(type), added));
            return;
        }
    }
    if (added < mt.getNumTerms()) {
        builder.reportError(std::format("Too few nodes({}) for multiterm({})", added, mt.getNumTerms()));
    }
}

void StackDumpQueryCreatorHelper::reportError(const QueryStackIterator& queryStack, const QueryBuilderBase& builder) {
    std::string_view stack = queryStack.getStack();
    Issue::report("Unable to create query tree from stack dump. Failed at position %ld out of %ld bytes %s",
                  queryStack.getPosition(), stack.size(), builder.error().c_str());
    LOG(error, "got bad query stack: %s", vespalib::HexDump(stack.data(), stack.size()).toString().c_str());
}

} // namespace search::query
