// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/juniper/query.h>
#include <vespa/searchlib/fef/properties.h>
#include <vespa/searchlib/query/proto_tree_iterator.h>
#include <vespa/searchlib/query/tree/query_to_protobuf.h>
#include <vespa/searchlib/query/tree/querybuilder.h>
#include <vespa/searchlib/query/tree/simplequery.h>
#include <vespa/searchsummary/docsummary/juniper_query_adapter.h>
#include <vespa/vespalib/gtest/gtest.h>

#include <string>
#include <vector>

using search::ProtobufQueryTree;
using search::ProtoTreeIterator;
using search::docsummary::JuniperQueryAdapter;
using search::fef::Properties;
using search::query::QueryBuilder;
using search::query::QueryToProtobuf;
using search::query::SimpleQueryNodeTypes;
using search::query::Weight;

namespace {

// Records the visited query items in prefix order.
class RecordingVisitor : public juniper::IQueryVisitor {
public:
    std::vector<std::string> visited;

    bool record(const std::string& name, int arity) {
        visited.push_back(name + "/" + std::to_string(arity));
        return true;
    }
    bool VisitAND(const juniper::QueryItem*, int arity) override { return record("AND", arity); }
    bool VisitOR(const juniper::QueryItem*, int arity) override { return record("OR", arity); }
    bool VisitNEAR(const juniper::QueryItem*, int arity, int) override { return record("NEAR", arity); }
    bool VisitWITHIN(const juniper::QueryItem*, int arity, int) override { return record("WITHIN", arity); }
    bool VisitRANK(const juniper::QueryItem*, int arity) override { return record("RANK", arity); }
    bool VisitPHRASE(const juniper::QueryItem*, int arity) override { return record("PHRASE", arity); }
    bool VisitANDNOT(const juniper::QueryItem*, int arity) override { return record("ANDNOT", arity); }
    bool VisitOther(const juniper::QueryItem*, int arity) override { return record("OTHER", arity); }
    void visitKeyword(const juniper::QueryItem*, std::string_view keyword, bool, bool) override {
        visited.push_back("keyword:" + std::string(keyword));
    }
};

} // namespace

TEST(JuniperQueryAdapterTest, sparse_tensor_items_are_ignored_and_traversal_continues) {
    QueryBuilder<SimpleQueryNodeTypes> builder;
    builder.addAnd(4);
    builder.addStringTerm("foo", "title", 1, Weight(100));
    builder.add_sparse_tensor_dot_product_term({{"a", 1.5}}, "emb", 2, Weight(100));
    builder.add_sparse_tensor_wand_term("qt", "emb", 3, Weight(100), 10, 0.0);
    builder.addStringTerm("bar", "title", 4, Weight(100));
    auto                node = builder.build();
    QueryToProtobuf     converter;
    ProtobufQueryTree   proto = converter.serialize(*node);
    Properties          highlight_terms;
    JuniperQueryAdapter adapter(nullptr, nullptr, std::make_unique<ProtoTreeIterator>(proto), highlight_terms);
    RecordingVisitor    visitor;
    EXPECT_TRUE(adapter.Traverse(&visitor));
    EXPECT_EQ((std::vector<std::string>{"AND/4", "keyword:foo", "OTHER/0", "OTHER/0", "keyword:bar"}),
              visitor.visited);
}

GTEST_MAIN_RUN_ALL_TESTS()
