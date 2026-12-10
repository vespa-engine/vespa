// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "stackdumpcreator.h"

#include "intermediatenodes.h"
#include "termnodes.h"

#include <vespa/check_require.h>
#include <vespa/searchlib/common/serialized_query_tree.h>
#include <vespa/searchlib/parsequery/parse.h>
#include <vespa/searchlib/util/rawbuf.h>
#include <vespa/vespalib/objects/nbo.h>
#include <vespa/vespalib/stllike/asciistream.h>
#include <vespa/vespalib/util/exceptions.h>
#include <vespa/vespalib/util/size_literals.h>

#include <vector>

using search::ParseItem;
using search::RawBuf;
using search::SerializedQueryTree;
using search::SerializedQueryTreeSP;
using std::string;
using std::vector;
using namespace search::query;

namespace {
class QueryNodeConverter : public QueryVisitor {
    RawBuf _buf;

    void visitNodes(const vector<Node*>& nodes) {
        for (auto node : nodes) {
            node->accept(*this);
        }
    }

    void appendString(std::string_view s) {
        _buf.preAlloc(sizeof(uint32_t) + s.size());
        _buf.appendCompressedPositiveNumber(s.size());
        _buf.append(s.data(), s.size());
    }

    void appendCompressedPositiveNumber(uint64_t n) { _buf.appendCompressedPositiveNumber(n); }

    void appendCompressedNumber(int64_t n) { _buf.appendCompressedNumber(n); }

    void appendLong(uint64_t l) {
        _buf.preAlloc(sizeof(uint64_t));
        _buf.Put64ToInet(l);
    }

    void appendByte(uint8_t i) {
        _buf.preAlloc(sizeof(uint8_t));
        _buf.append(&i, sizeof(uint8_t));
    }

    void append_type_and_features(ParseItem::ItemType type, uint8_t item_features) {
        uint32_t type_code = static_cast<uint32_t>(type);
        CHECK(type_code < ParseItem::item_type_extension_mark + 0x80);
        if (type_code >= ParseItem::item_type_extension_mark) {
            appendByte(ParseItem::item_type_extension_mark | item_features);
            appendByte(type - ParseItem::item_type_extension_mark);
        } else {
            appendByte(type_code | item_features);
        }
    }

    void appendDouble(double i) {
        _buf.preAlloc(sizeof(double));
        double nboVal = vespalib::nbo::n2h(i);
        _buf.append(&nboVal, sizeof(double));
    }
    void append(const std::string& s) { appendString(s); }
    void append(uint64_t l) { appendLong(l); }

    template <typename V> void appendPredicateQueryTermVector(const V& v);

    void createComplexIntermediate(const Term& node, const std::vector<Node*>& children, ParseItem::ItemType type,
                                   uint8_t features) {
        uint8_t flags = 0;
        if (!node.isRanked()) {
            flags |= ParseItem::IFLAG_NORANK;
        }
        if (!node.usePositionData()) {
            flags |= ParseItem::IFLAG_NOPOSITIONDATA;
        }
        if (flags != 0) {
            features |= ParseItem::IF_FLAGS;
        }
        append_type_and_features(type, features);
        appendCompressedNumber(node.getWeight().percent());
        if ((features & ParseItem::IF_FLAGS) != 0) {
            appendByte(flags);
        }
        appendCompressedPositiveNumber(children.size());
        appendString(node.getView());
        visitNodes(children);
    }

    void createIntermediate(const Intermediate& node, ParseItem::ItemType type) {
        append_type_and_features(type, 0);
        appendCompressedPositiveNumber(node.getChildren().size());
        visitNodes(node.getChildren());
    }

    void createIntermediate(const Intermediate& node, ParseItem::ItemType type, size_t distance) {
        append_type_and_features(type, 0);
        appendCompressedPositiveNumber(node.getChildren().size());
        appendCompressedPositiveNumber(distance);
        visitNodes(node.getChildren());
    }

    void createIntermediate(const Intermediate& node, ParseItem::ItemType type, const std::string& view) {
        append_type_and_features(type, 0);
        appendCompressedPositiveNumber(node.getChildren().size());
        appendString(view);
        visitNodes(node.getChildren());
    }

    void createIntermediateX(const Intermediate& node, ParseItem::ItemType type, size_t target_num_hits,
                             const std::string& view) {
        append_type_and_features(type, 0);
        appendCompressedPositiveNumber(node.getChildren().size());
        appendCompressedPositiveNumber(target_num_hits);
        appendString(view);
        visitNodes(node.getChildren());
    }

    void visit(And& node) override { createIntermediate(node, ParseItem::ITEM_AND); }

    void visit(AndNot& node) override { createIntermediate(node, ParseItem::ITEM_NOT); }

    void visit(Near& node) override { createIntermediate(node, ParseItem::ITEM_NEAR, node.getDistance()); }

    void visit(ONear& node) override { createIntermediate(node, ParseItem::ITEM_ONEAR, node.getDistance()); }

    void visit(Or& node) override { createIntermediate(node, ParseItem::ITEM_OR); }

    void visit(WeakAnd& node) override {
        createIntermediateX(node, ParseItem::ITEM_WEAK_AND, node.getTargetNumHits(), "");
    }

    void visit(Equiv& node) override { createIntermediate(node, ParseItem::ITEM_EQUIV); }

    void visit(SameElement& node) override {
        if (node.getId() == 0) {
            createIntermediate(node, ParseItem::ITEM_SAME_ELEMENT, node.getView());
            return;
        }
        // A unique id (e.g. for a query item label) is only given when set, as the container does
        append_type_and_features(ParseItem::ITEM_SAME_ELEMENT, static_cast<uint8_t>(ParseItem::IF_UNIQUEID));
        appendCompressedPositiveNumber(node.getId());
        appendCompressedPositiveNumber(node.getChildren().size());
        appendString(node.getView());
        visitNodes(node.getChildren());
    }

    void visit(Phrase& node) override {
        createComplexIntermediate(node, node.getChildren(), ParseItem::ITEM_PHRASE,
                                  static_cast<uint8_t>(ParseItem::IF_WEIGHT));
    }

    template <typename NODE> void createWeightedSet(NODE& node, ParseItem::ItemType type, uint8_t features) {
        uint8_t flags = 0;
        if (!node.isRanked()) {
            flags |= ParseItem::IFLAG_NORANK;
        }
        // usePositionData should not have any effect
        // but is propagated anyway
        if (!node.usePositionData()) {
            flags |= ParseItem::IFLAG_NOPOSITIONDATA;
        }
        if (flags != 0) {
            features |= ParseItem::IF_FLAGS;
        }
        append_type_and_features(type, features);
        if ((features & ParseItem::IF_WEIGHT) != 0) {
            appendCompressedNumber(node.getWeight().percent());
        }
        if ((features & ParseItem::IF_FLAGS) != 0) {
            appendByte(flags);
        }
        appendCompressedPositiveNumber(node.getNumTerms());
        appendString(node.getView());
    }

    void createMultiTermNodes(const MultiTerm& mt) {
        for (size_t i = 0; i < mt.getNumTerms(); ++i) {
            auto term = mt.getAsString(i);
            append_type_and_features(ParseItem::ITEM_PURE_WEIGHTED_STRING,
                                     static_cast<uint8_t>(ParseItem::IF_WEIGHT));
            appendCompressedNumber(term.second.percent());
            appendString(term.first);
        }
    }

    void visit(WeightedSetTerm& node) override {
        createWeightedSet(node, ParseItem::ITEM_WEIGHTED_SET, static_cast<uint8_t>(ParseItem::IF_WEIGHT));
        createMultiTermNodes(node);
    }

    void visit(DotProduct& node) override {
        createWeightedSet(node, ParseItem::ITEM_DOT_PRODUCT, static_cast<uint8_t>(ParseItem::IF_WEIGHT));
        createMultiTermNodes(node);
    }

    void visit(WandTerm& node) override {
        createWeightedSet(node, ParseItem::ITEM_WAND, static_cast<uint8_t>(ParseItem::IF_WEIGHT));
        appendCompressedPositiveNumber(node.getTargetNumHits());
        appendDouble(node.getScoreThreshold());
        appendDouble(node.getThresholdBoostFactor());
        createMultiTermNodes(node);
    }

    void visit(Rank& node) override { createIntermediate(node, ParseItem::ITEM_RANK); }

    void visit(LabelWrapper& node) override {
        append_type_and_features(ParseItem::ITEM_LABEL_WRAPPER, static_cast<uint8_t>(ParseItem::IF_UNIQUEID));
        appendCompressedPositiveNumber(node.getId());
        appendCompressedPositiveNumber(node.getChildren().size());
        appendDouble(node.getLabelScore());
        visitNodes(node.getChildren());
    }

    template <typename T> void appendTerm(const TermBase<T>& node);

    void createTermNode(const Term& node, ParseItem::ItemType type) {
        uint8_t features = ParseItem::IF_WEIGHT | ParseItem::IF_UNIQUEID;
        uint8_t flags = 0;
        if (!node.isRanked()) {
            flags |= ParseItem::IFLAG_NORANK;
        }
        if (!node.usePositionData()) {
            flags |= ParseItem::IFLAG_NOPOSITIONDATA;
        }
        if (node.prefix_match()) {
            flags |= ParseItem::IFLAG_PREFIX_MATCH;
        }
        if (flags != 0) {
            features |= ParseItem::IF_FLAGS;
        }
        append_type_and_features(type, features);
        appendCompressedNumber(node.getWeight().percent());
        appendCompressedPositiveNumber(node.getId());
        if ((features & ParseItem::IF_FLAGS) != 0) {
            appendByte(flags);
        }
        appendString(node.getView());
    }

    template <class Term> void createTerm(const Term& node, ParseItem::ItemType type) {
        createTermNode(node, type);
        appendTerm(node);
    }

    void visit(NumberTerm& node) override { createTerm(node, ParseItem::ITEM_NUMTERM); }

    void visit(LocationTerm& node) override { createTerm(node, ParseItem::ITEM_GEO_LOCATION_TERM); }

    void visit(TrueQueryNode&) override { append_type_and_features(ParseItem::ITEM_TRUE, 0); }

    void visit(FalseQueryNode&) override { append_type_and_features(ParseItem::ITEM_FALSE, 0); }

    void visit(PrefixTerm& node) override { createTerm(node, ParseItem::ITEM_PREFIXTERM); }

    void visit(RangeTerm& node) override { createTerm(node, ParseItem::ITEM_NUMTERM); }

    void visit(StringRangeTerm& node) override {
        createTermNode(node, ParseItem::ITEM_STRING_RANGE_TERM);
        const auto& range = node.getTerm();
        bool        left_unbounded = !range || !range->left;
        bool        right_unbounded = !range || !range->right;
        bool        left_closed = !range || range->left_closed;
        bool        right_closed = !range || range->right_closed;
        uint8_t     flags = 0;
        if (left_unbounded) {
            flags |= ParseItem::SRT_LEFT_UNBOUNDED;
        }
        if (right_unbounded) {
            flags |= ParseItem::SRT_RIGHT_UNBOUNDED;
        }
        if (left_closed) {
            flags |= ParseItem::SRT_LEFT_CLOSED;
        }
        if (right_closed) {
            flags |= ParseItem::SRT_RIGHT_CLOSED;
        }
        appendByte(flags);
        if (!left_unbounded) { // This implies that we have a value
            appendString(*range->left);
        }
        if (!right_unbounded) { // This implies that we have a value
            appendString(*range->right);
        }
        appendCompressedNumber(range.has_value() ? range->range_limit : 0);
    }

    void visit(StringTerm& node) override { createTerm(node, ParseItem::ITEM_TERM); }

    void visit(SubstringTerm& node) override { createTerm(node, ParseItem::ITEM_SUBSTRINGTERM); }

    void visit(SuffixTerm& node) override { createTerm(node, ParseItem::ITEM_SUFFIXTERM); }

    void visit(PredicateQuery& node) override { createTerm(node, ParseItem::ITEM_PREDICATE_QUERY); }

    void visit(RegExpTerm& node) override { createTerm(node, ParseItem::ITEM_REGEXP); }

    void visit(FuzzyTerm& node) override {
        createTerm(node, ParseItem::ITEM_FUZZY);
        appendCompressedPositiveNumber(node.max_edit_distance());
        appendCompressedPositiveNumber(node.prefix_lock_length());
    }

    void visit(NearestNeighborTerm& node) override {
        createTermNode(node, ParseItem::ITEM_NEAREST_NEIGHBOR);
        appendString(node.get_query_tensor_name());
        appendCompressedPositiveNumber(node.get_target_num_hits());
        appendCompressedPositiveNumber(node.get_allow_approximate() ? 0x1 : 0x0);
        appendCompressedPositiveNumber(node.get_explore_additional_hits());
        appendDouble(node.get_distance_threshold());
    }

    void visit(SparseTensorWandTerm&) override {
        throw vespalib::IllegalArgumentException("SparseTensorWandTerm cannot be serialized as a stack dump");
    }

    void visit(SparseTensorDotProductTerm&) override {
        throw vespalib::IllegalArgumentException("SparseTensorDotProductTerm cannot be serialized as a stack dump");
    }

    void visit(InTerm& node) override {
        bool is_string = (node.getType() == MultiTerm::Type::STRING);
        auto item_type = is_string ? ParseItem::ITEM_STRING_IN : ParseItem::ITEM_NUMERIC_IN;
        createWeightedSet(node, item_type, 0);
        auto num_terms = node.getNumTerms();
        if (is_string) {
            for (size_t i = 0; i < num_terms; ++i) {
                appendString(node.getAsString(i).first);
            }
        } else {
            for (size_t i = 0; i < num_terms; ++i) {
                appendLong(node.getAsInteger(i).first);
            }
        }
    }

    void visit(WordAlternatives& node) override {
        createTermNode(node, ParseItem::ITEM_WORD_ALTERNATIVES);
        appendCompressedPositiveNumber(node.getNumTerms());
        for (const auto& term : node.getChildren()) {
            append_type_and_features(ParseItem::ITEM_PURE_WEIGHTED_STRING,
                                     static_cast<uint8_t>(ParseItem::IF_WEIGHT));
            const std::string& word = term->getTerm();
            auto               weight = term->getWeight();
            appendCompressedNumber(weight.percent());
            appendString(word);
        }
    }

public:
    QueryNodeConverter() : _buf(4_Ki) {}

    string getStackDump() { return string(_buf.GetDrainPos(), _buf.GetDrainPos() + _buf.GetUsedLen()); }
};

template <typename T> void QueryNodeConverter::appendTerm(const TermBase<T>& node) {
    vespalib::asciistream ost;
    ost << node.getTerm();
    appendString(ost.view());
}
template <> void QueryNodeConverter::appendTerm(const TermBase<string>& node) {
    appendString(node.getTerm());
}
template <> void QueryNodeConverter::appendTerm(const TermBase<PredicateQueryTerm::UP>& node) {
    const PredicateQueryTerm& term = *node.getTerm();
    appendPredicateQueryTermVector(term.getFeatures());
    appendPredicateQueryTermVector(term.getRangeFeatures());
}
template <typename V> void QueryNodeConverter::appendPredicateQueryTermVector(const V& v) {
    appendCompressedNumber(v.size());
    for (const auto& entry : v) {
        append(entry.getKey());
        append(entry.getValue());
        append(entry.getSubQueryBitmap());
    }
}
} // namespace

string StackDumpCreator::create(const Node& node) {
    QueryNodeConverter converter;
    const_cast<Node&>(node).accept(converter);
    return converter.getStackDump();
}

SerializedQueryTreeSP StackDumpCreator::createSerializedQueryTree(const Node& node) {
    string stackDump = create(node);
    return SerializedQueryTree::fromStackDump(stackDump);
}

using namespace search::query;
