// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/eval/eval/fast_value.h>
#include <vespa/eval/eval/tensor_spec.h>
#include <vespa/eval/eval/value.h>
#include <vespa/eval/eval/value_codec.h>
#include <vespa/searchcommon/attribute/config.h>
#include <vespa/searchlib/attribute/address_space_components.h>
#include <vespa/searchlib/attribute/address_space_usage.h>
#include <vespa/searchlib/attribute/attributefactory.h>
#include <vespa/searchlib/attribute/i_docid_with_float_weight_posting_store.h>
#include <vespa/searchlib/tensor/direct_tensor_posting_attribute.h>
#include <vespa/searchlib/tensor/serialized_tensor_posting_attribute.h>
#include <vespa/vespalib/datastore/compaction_strategy.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/exceptions.h>
#include <vespa/vespalib/util/shared_string_repo.h>

#include <cmath>
#include <filesystem>
#include <limits>

using search::AddressSpaceComponents;
using search::AttributeFactory;
using search::AttributeVector;
using search::attribute::BasicType;
using search::attribute::CollectionType;
using search::attribute::Config;
using search::tensor::DirectTensorPostingAttribute;
using search::tensor::ITensorPostingAttribute;
using search::tensor::SerializedTensorPostingAttribute;
using search::tensor::TensorAttribute;
using vespalib::SharedStringRepo;
using vespalib::eval::FastValueBuilderFactory;
using vespalib::eval::TensorSpec;
using vespalib::eval::Value;
using vespalib::eval::ValueType;

namespace {

const std::string test_dir = "test_data";

Config make_config(const std::string& type_spec, bool fast_search = true) {
    Config cfg(BasicType::TENSOR, CollectionType::SINGLE, fast_search);
    cfg.setTensorType(ValueType::from_spec(type_spec));
    cfg.set_tensor_label_postings(true);
    return cfg;
}

std::unique_ptr<Value> make_value(const TensorSpec& spec) {
    return vespalib::eval::value_from_spec(spec, FastValueBuilderFactory::get());
}

TensorSpec sparse(std::vector<std::pair<std::string, double>> cells) {
    TensorSpec spec("tensor(x{})");
    for (const auto& [label, value] : cells) {
        spec.add({{"x", label}}, value);
    }
    return spec;
}

} // namespace

// The parameter is whether the attribute has fast-search, which selects between
// DirectTensorPostingAttribute (true) and SerializedTensorPostingAttribute (false).
class TensorPostingAttributeTest : public ::testing::TestWithParam<bool> {
protected:
    std::string                      _type_spec;
    std::shared_ptr<AttributeVector> _attr;
    std::shared_ptr<TensorAttribute> _tensor_attr;
    const ITensorPostingAttribute*   _posting_attr;

    TensorPostingAttributeTest() : _type_spec("tensor(x{})"), _posting_attr(nullptr) {
        std::filesystem::create_directories(test_dir);
        setup(_type_spec);
    }
    ~TensorPostingAttributeTest() override { std::filesystem::remove_all(test_dir); }

    void create(const std::string& type_spec) {
        _type_spec = type_spec;
        _attr = AttributeFactory::createAttribute(test_dir + "/my_attr", make_config(type_spec, GetParam()));
        _tensor_attr = std::dynamic_pointer_cast<TensorAttribute>(_attr);
        ASSERT_TRUE(_tensor_attr);
        _posting_attr = dynamic_cast<const ITensorPostingAttribute*>(_attr.get());
        ASSERT_TRUE(_posting_attr != nullptr);
        if (GetParam()) {
            ASSERT_TRUE(std::dynamic_pointer_cast<DirectTensorPostingAttribute>(_attr));
        } else {
            ASSERT_TRUE(std::dynamic_pointer_cast<SerializedTensorPostingAttribute>(_attr));
        }
    }

    void setup(const std::string& type_spec) {
        create(type_spec);
        _attr->addReservedDoc();
    }

    void ensure_space(uint32_t docid) {
        while (_attr->getNumDocs() <= docid) {
            uint32_t new_docid = 0;
            _attr->addDoc(new_docid);
        }
    }

    void set_tensor(uint32_t docid, const TensorSpec& spec) {
        ensure_space(docid);
        _tensor_attr->setTensor(docid, *make_value(spec));
        _attr->commit();
    }

    void two_phase_set_tensor(uint32_t docid, const TensorSpec& spec) {
        ensure_space(docid);
        auto value = make_value(spec);
        auto prepare_result = _tensor_attr->prepare_set_tensor(docid, *value);
        _tensor_attr->complete_set_tensor(docid, *value, std::move(prepare_result));
        _attr->commit();
    }

    void clear_doc(uint32_t docid) {
        _attr->clearDoc(docid);
        _attr->commit();
    }

    std::vector<std::pair<uint32_t, float>> weighted_postings(const std::string& label) const {
        std::vector<std::pair<uint32_t, float>> result;
        const auto*                             store = _tensor_attr->label_posting_store();
        EXPECT_TRUE(store != nullptr);
        auto snapshot = store->get_dictionary_snapshot();
        auto lookup = store->lookup(label, snapshot);
        if (!lookup.posting_idx.valid()) {
            return result;
        }
        EXPECT_TRUE(store->has_btree_iterator(lookup.posting_idx));
        float min = std::numeric_limits<float>::max();
        float max = std::numeric_limits<float>::lowest();
        for (auto it = store->create(lookup.posting_idx); it.valid(); ++it) {
            result.emplace_back(it.getKey(), it.getData());
            min = std::min(min, it.getData());
            max = std::max(max, it.getData());
        }
        EXPECT_EQ(lookup.posting_size, result.size());
        // the (frozen) iterator aggregate is what query threads use
        auto frozen_range = store->create(lookup.posting_idx).getAggregated();
        EXPECT_EQ(min, frozen_range.getMin());
        EXPECT_EQ(max, frozen_range.getMax());
        return result;
    }

    std::vector<uint32_t> postings(const std::string& label) const {
        std::vector<uint32_t> result;
        for (const auto& [docid, weight] : weighted_postings(label)) {
            result.push_back(docid);
        }
        return result;
    }

    uint32_t num_labels() const { return _posting_attr->get_label_dictionary().size(); }
    uint64_t total_subspaces() const { return _posting_attr->get_total_subspaces(); }

    static size_t active_strings() { return SharedStringRepo::stats().active_entries; }

    TensorSpec stored(uint32_t docid) const { return TensorSpec::from_value(*_tensor_attr->getTensor(docid)); }

    void save_and_load() {
        ASSERT_TRUE(_attr->save());
        create(_type_spec);
        ASSERT_TRUE(_attr->load());
    }
};

using Docids = std::vector<uint32_t>;
using WeightedDocids = std::vector<std::pair<uint32_t, float>>;

TEST_P(TensorPostingAttributeTest, empty_attribute_has_no_labels) {
    EXPECT_EQ(0u, num_labels());
    EXPECT_EQ(0u, total_subspaces());
    EXPECT_EQ(Docids(), postings("a"));
    EXPECT_EQ(Docids(), postings(""));
}

TEST_P(TensorPostingAttributeTest, set_tensor_adds_postings_for_labels) {
    set_tensor(1, sparse({{"a", 1}, {"b", 2}}));
    set_tensor(2, sparse({{"b", 3}, {"c", 4}}));
    set_tensor(3, sparse({{"a", 5}}));
    EXPECT_EQ(3u, num_labels());
    EXPECT_EQ(5u, total_subspaces());
    EXPECT_EQ(Docids({1, 3}), postings("a"));
    EXPECT_EQ(Docids({1, 2}), postings("b"));
    EXPECT_EQ(Docids({2}), postings("c"));
    EXPECT_EQ(Docids(), postings("d"));
    EXPECT_EQ(sparse({{"a", 1}, {"b", 2}}), stored(1));
}

TEST_P(TensorPostingAttributeTest, labels_are_matched_cased) {
    set_tensor(1, sparse({{"Foo", 1}}));
    set_tensor(2, sparse({{"foo", 1}}));
    EXPECT_EQ(Docids({1}), postings("Foo"));
    EXPECT_EQ(Docids({2}), postings("foo"));
    EXPECT_EQ(Docids(), postings("FOO"));
}

TEST_P(TensorPostingAttributeTest, replacing_tensor_updates_postings_and_dictionary) {
    set_tensor(1, sparse({{"a", 1}, {"b", 2}}));
    set_tensor(2, sparse({{"b", 3}}));
    set_tensor(1, sparse({{"b", 7}, {"c", 8}}));
    EXPECT_EQ(Docids(), postings("a"));
    EXPECT_EQ(Docids({1, 2}), postings("b"));
    EXPECT_EQ(Docids({1}), postings("c"));
    EXPECT_EQ(2u, num_labels());
    EXPECT_EQ(3u, total_subspaces());
    EXPECT_EQ(sparse({{"b", 7}, {"c", 8}}), stored(1));
}

TEST_P(TensorPostingAttributeTest, two_phase_set_tensor_updates_postings) {
    two_phase_set_tensor(1, sparse({{"a", 1}}));
    two_phase_set_tensor(1, sparse({{"b", 1}}));
    EXPECT_EQ(Docids(), postings("a"));
    EXPECT_EQ(Docids({1}), postings("b"));
    EXPECT_EQ(1u, num_labels());
}

TEST_P(TensorPostingAttributeTest, clear_doc_removes_postings) {
    set_tensor(1, sparse({{"a", 1}, {"b", 2}}));
    set_tensor(2, sparse({{"b", 3}}));
    clear_doc(1);
    EXPECT_EQ(Docids(), postings("a"));
    EXPECT_EQ(Docids({2}), postings("b"));
    EXPECT_EQ(1u, num_labels());
    EXPECT_EQ(1u, total_subspaces());
    clear_doc(2);
    EXPECT_EQ(0u, num_labels());
    EXPECT_EQ(0u, total_subspaces());
}

TEST_P(TensorPostingAttributeTest, empty_label_is_handled) {
    set_tensor(1, sparse({{"", 1}}));
    EXPECT_EQ(Docids({1}), postings(""));
    clear_doc(1);
    EXPECT_EQ(Docids(), postings(""));
    EXPECT_EQ(0u, num_labels());
}

TEST_P(TensorPostingAttributeTest, labels_with_nul_get_postings) {
    const std::string ax("a\0x", 3);
    const std::string ay("a\0y", 3);
    set_tensor(1, sparse({{ax, 1}, {ay, 2}, {"b", 3}}));
    set_tensor(2, sparse({{ay, 4}, {"b", 5}}));
    EXPECT_EQ(3u, num_labels());
    EXPECT_EQ(5u, total_subspaces());
    EXPECT_EQ(Docids(), postings("a"));
    EXPECT_EQ(WeightedDocids({{1, 1.0f}}), weighted_postings(ax));
    EXPECT_EQ(WeightedDocids({{1, 2.0f}, {2, 4.0f}}), weighted_postings(ay));
    EXPECT_EQ(Docids({1, 2}), postings("b"));
    EXPECT_EQ(sparse({{ay, 4}, {"b", 5}}), stored(2));
    set_tensor(1, sparse({{ax, 1}, {ay, 7}, {"b", 3}}));
    EXPECT_EQ(WeightedDocids({{1, 7.0f}, {2, 4.0f}}), weighted_postings(ay));
    save_and_load();
    EXPECT_EQ(3u, num_labels());
    EXPECT_EQ(5u, total_subspaces());
    EXPECT_EQ(WeightedDocids({{1, 1.0f}}), weighted_postings(ax));
    EXPECT_EQ(WeightedDocids({{1, 7.0f}, {2, 4.0f}}), weighted_postings(ay));
    EXPECT_EQ(Docids({1, 2}), postings("b"));
    set_tensor(1, sparse({{ax, 1}}));
    clear_doc(2);
    EXPECT_EQ(1u, num_labels());
    EXPECT_EQ(1u, total_subspaces());
    EXPECT_EQ(Docids({1}), postings(ax));
    EXPECT_EQ(Docids(), postings(ay));
    EXPECT_EQ(sparse({{ax, 1}}), stored(1));
}

TEST_P(TensorPostingAttributeTest, label_can_be_removed_and_added_again) {
    // Label not used by other tests, so a leaked string id from those does not hide a leak here
    const std::string a("removed_and_added_a");
    auto              strings_before = active_strings();
    set_tensor(1, sparse({{a, 1}}));
    clear_doc(1);
    EXPECT_EQ(0u, num_labels());
    EXPECT_EQ(Docids(), postings(a));
    set_tensor(2, sparse({{a, 2}}));
    EXPECT_EQ(1u, num_labels());
    EXPECT_EQ(WeightedDocids({{2, 2.0f}}), weighted_postings(a));
    // Remove and add again within the same generation, while a reader is present
    ensure_space(3);
    {
        auto guard = _attr->takeGenerationGuard();
        _attr->clearDoc(2);
        _tensor_attr->setTensor(3, *make_value(sparse({{a, 3}})));
        _attr->commit();
        EXPECT_EQ(WeightedDocids({{3, 3.0f}}), weighted_postings(a));
    }
    // All references to the string id of the label are released
    clear_doc(3);
    _attr->commit();
    EXPECT_EQ(0u, num_labels());
    EXPECT_EQ(strings_before, active_strings());
}

TEST_P(TensorPostingAttributeTest, string_ids_are_released_when_attribute_is_destroyed) {
    // Labels not used by other tests, so leaked string ids from those do not hide leaks here
    const std::string a("destroyed_a");
    const std::string b("destroyed_b");
    const std::string c("destroyed_c");
    auto              strings_before = active_strings();
    set_tensor(1, sparse({{a, 1}, {b, 2}}));
    set_tensor(2, sparse({{b, 3}, {c, 4}}));
    // Load rebuilds postings, and destroys the old attribute
    save_and_load();
    EXPECT_EQ(3u, num_labels());
    {
        // Removed entries are held while a reader is present
        auto guard = _attr->takeGenerationGuard();
        clear_doc(1);
        EXPECT_EQ(2u, num_labels());
    }
    EXPECT_LT(strings_before, active_strings());
    _posting_attr = nullptr;
    _tensor_attr.reset();
    _attr.reset();
    EXPECT_EQ(strings_before, active_strings());
}

TEST_P(TensorPostingAttributeTest, label_dictionary_is_compacted) {
    // Enough removed labels to pass the dead bytes slack of the compaction strategy
    constexpr uint32_t num_docs = 20000;
    for (uint32_t docid = 1; docid < num_docs; ++docid) {
        ensure_space(docid);
        _tensor_attr->setTensor(docid, *make_value(sparse({{"common", 1}, {"label" + std::to_string(docid), 2}})));
    }
    _attr->commit();
    EXPECT_EQ(num_docs, num_labels());
    {
        // Removed entries are held while a reader is present
        auto guard = _attr->takeGenerationGuard();
        for (uint32_t docid = 1; docid < num_docs; ++docid) {
            if ((docid % 10) != 0) {
                _attr->clearDoc(docid);
            }
        }
        _attr->commit();
        EXPECT_LT(0u, _posting_attr->get_label_dictionary().get_memory_usage().allocatedBytesOnHold());
        EXPECT_EQ(Docids({10}), postings("label10"));
    }
    for (uint32_t i = 0; i < 5; ++i) {
        _attr->commit(search::CommitParam::UpdateStats::FORCE);
    }
    auto usage = _posting_attr->get_label_dictionary().get_memory_usage();
    EXPECT_GT(vespalib::datastore::CompactionStrategy::DEAD_BYTES_SLACK, usage.deadBytes());
    EXPECT_EQ(1u + (num_docs - 1) / 10, num_labels());
    for (uint32_t docid = 1; docid < num_docs; ++docid) {
        auto label = "label" + std::to_string(docid);
        ASSERT_EQ(((docid % 10) == 0) ? Docids({docid}) : Docids(), postings(label)) << label;
    }
    EXPECT_EQ((num_docs - 1) / 10, postings("common").size());
}

TEST_P(TensorPostingAttributeTest, compact_lid_space_and_shrink_removes_postings) {
    set_tensor(1, sparse({{"a", 1}}));
    set_tensor(2, sparse({{"a", 1}, {"b", 1}}));
    set_tensor(3, sparse({{"b", 1}}));
    _attr->compactLidSpace(2);
    EXPECT_EQ(Docids({1}), postings("a"));
    EXPECT_EQ(Docids(), postings("b"));
    EXPECT_EQ(1u, num_labels());
    EXPECT_EQ(1u, total_subspaces());
    _attr->shrinkLidSpace();
    EXPECT_EQ(Docids({1}), postings("a"));
}

TEST_P(TensorPostingAttributeTest, many_documents_per_label) {
    constexpr uint32_t num_docs = 5000;
    for (uint32_t docid = 1; docid < num_docs; ++docid) {
        ensure_space(docid);
        _tensor_attr->setTensor(docid, *make_value(sparse({{"all", 1}, {(docid % 2 == 0) ? "even" : "odd", 1}})));
    }
    _attr->commit();
    EXPECT_EQ(3u, num_labels());
    EXPECT_EQ(num_docs - 1, postings("all").size());
    EXPECT_EQ(num_docs / 2, postings("odd").size());
    for (uint32_t docid = 1; docid < num_docs; ++docid) {
        if (docid % 3 == 0) {
            _attr->clearDoc(docid);
        }
    }
    _attr->commit();
    auto all = postings("all");
    EXPECT_EQ(num_docs - 1 - (num_docs - 1) / 3, all.size());
    EXPECT_TRUE(std::none_of(all.begin(), all.end(), [](uint32_t docid) { return docid % 3 == 0; }));
}

TEST_P(TensorPostingAttributeTest, weight_range_is_maintained_for_large_posting_lists) {
    // large enough for the posting list to be a btree with a bitvector
    constexpr uint32_t num_docs = 5000;
    auto               weight = [](uint32_t docid) { return double(docid % 100) - 50.0; };
    for (uint32_t docid = 1; docid < num_docs; ++docid) {
        ensure_space(docid);
        _tensor_attr->setTensor(docid, *make_value(sparse({{"a", weight(docid)}})));
    }
    _attr->commit();
    auto range_of = [&]() {
        auto  postings = weighted_postings("a");
        float min = std::numeric_limits<float>::max();
        float max = std::numeric_limits<float>::lowest();
        for (const auto& [docid, w] : postings) {
            min = std::min(min, w);
            max = std::max(max, w);
        }
        return std::make_pair(min, max);
    };
    EXPECT_EQ(1u, _attr->getStatus().getBitVectors());
    EXPECT_EQ(std::make_pair(-50.0f, 49.0f), range_of());
    // lower all max weights (needs recalculation of the aggregates)
    for (uint32_t docid = 1; docid < num_docs; ++docid) {
        if (weight(docid) == 49.0) {
            _tensor_attr->setTensor(docid, *make_value(sparse({{"a", 10}})));
        }
    }
    _attr->commit();
    EXPECT_EQ(std::make_pair(-50.0f, 48.0f), range_of());
    // remove all docs with min weight
    for (uint32_t docid = 1; docid < num_docs; ++docid) {
        if (weight(docid) == -50.0) {
            _attr->clearDoc(docid);
        }
    }
    _attr->commit();
    EXPECT_EQ(std::make_pair(-49.0f, 48.0f), range_of());
    // raise one weight above the max
    set_tensor(7, sparse({{"a", 1000}}));
    EXPECT_EQ(std::make_pair(-49.0f, 1000.0f), range_of());
}

TEST_P(TensorPostingAttributeTest, save_and_load_rebuilds_postings) {
    set_tensor(1, sparse({{"a", 1}, {"b", 2}}));
    set_tensor(2, sparse({{"b", 3}, {"c", 4}}));
    set_tensor(4, sparse({{"a", 5}}));
    save_and_load();
    EXPECT_EQ(3u, num_labels());
    EXPECT_EQ(5u, total_subspaces());
    EXPECT_EQ(Docids({1, 4}), postings("a"));
    EXPECT_EQ(Docids({1, 2}), postings("b"));
    EXPECT_EQ(Docids({2}), postings("c"));
    EXPECT_EQ(sparse({{"b", 3}, {"c", 4}}), stored(2));
    // postings are maintained after load
    set_tensor(4, sparse({{"c", 1}}));
    clear_doc(1);
    EXPECT_EQ(Docids(), postings("a"));
    EXPECT_EQ(Docids({2}), postings("b"));
    EXPECT_EQ(Docids({2, 4}), postings("c"));
    EXPECT_EQ(2u, num_labels());
    EXPECT_EQ(3u, total_subspaces());
}

TEST_P(TensorPostingAttributeTest, address_space_usage_has_no_enum_store) {
    auto usage = _attr->getAddressSpaceUsage();
    EXPECT_EQ(0u, usage.get_all().count(AddressSpaceComponents::enum_store));
    EXPECT_EQ(1u, usage.get_all().count(AddressSpaceComponents::tensor_store));
}

TEST_P(TensorPostingAttributeTest, posting_lists_have_cell_values_as_weights) {
    set_tensor(1, sparse({{"a", 1.5}, {"b", -2}}));
    set_tensor(2, sparse({{"a", 0.25}}));
    EXPECT_EQ(WeightedDocids({{1, 1.5f}, {2, 0.25f}}), weighted_postings("a"));
    EXPECT_EQ(WeightedDocids({{1, -2.0f}}), weighted_postings("b"));
    // only cell values changed
    set_tensor(1, sparse({{"a", 7}, {"b", -2}}));
    EXPECT_EQ(WeightedDocids({{1, 7.0f}, {2, 0.25f}}), weighted_postings("a"));
    EXPECT_EQ(WeightedDocids({{1, -2.0f}}), weighted_postings("b"));
    set_tensor(2, sparse({{"a", -3}, {"b", 4}}));
    EXPECT_EQ(WeightedDocids({{1, 7.0f}, {2, -3.0f}}), weighted_postings("a"));
    EXPECT_EQ(WeightedDocids({{1, -2.0f}, {2, 4.0f}}), weighted_postings("b"));
    EXPECT_EQ(2u, num_labels());
}

TEST_P(TensorPostingAttributeTest, nan_cell_value_gives_zero_weight) {
    set_tensor(1, sparse({{"a", std::numeric_limits<double>::quiet_NaN()}, {"b", 2}}));
    EXPECT_EQ(WeightedDocids({{1, 0.0f}}), weighted_postings("a"));
    EXPECT_EQ(WeightedDocids({{1, 2.0f}}), weighted_postings("b"));
}

TEST_P(TensorPostingAttributeTest, double_cell_values_are_converted_to_finite_float_weights) {
    constexpr double inf = std::numeric_limits<double>::infinity();
    constexpr float  max = std::numeric_limits<float>::max();
    set_tensor(1, sparse({{"a", 1.00000001},
                          {"b", -1.00000001},
                          {"c", 1e-46},
                          {"d", -1e-46},
                          {"e", 1e300},
                          {"f", -1e300},
                          {"g", inf},
                          {"h", -inf}}));
    EXPECT_EQ(WeightedDocids({{1, 1.0f}}), weighted_postings("a"));
    EXPECT_EQ(WeightedDocids({{1, -1.0f}}), weighted_postings("b"));
    EXPECT_EQ(WeightedDocids({{1, 0.0f}}), weighted_postings("c"));
    EXPECT_EQ(WeightedDocids({{1, -0.0f}}), weighted_postings("d"));
    EXPECT_EQ(WeightedDocids({{1, max}}), weighted_postings("e"));
    EXPECT_EQ(WeightedDocids({{1, -max}}), weighted_postings("f"));
    EXPECT_EQ(WeightedDocids({{1, max}}), weighted_postings("g"));
    EXPECT_EQ(WeightedDocids({{1, -max}}), weighted_postings("h"));
}

TEST_P(TensorPostingAttributeTest, infinite_float_cell_values_are_capped) {
    setup("tensor<float>(x{})");
    constexpr float inf = std::numeric_limits<float>::infinity();
    constexpr float max = std::numeric_limits<float>::max();
    set_tensor(1, TensorSpec("tensor<float>(x{})").add({{"x", "a"}}, inf).add({{"x", "b"}}, -inf));
    EXPECT_EQ(WeightedDocids({{1, max}}), weighted_postings("a"));
    EXPECT_EQ(WeightedDocids({{1, -max}}), weighted_postings("b"));
}

TEST_P(TensorPostingAttributeTest, weights_are_converted_from_other_cell_types) {
    setup("tensor<int8>(x{})");
    set_tensor(1, TensorSpec("tensor<int8>(x{})").add({{"x", "a"}}, -5).add({{"x", "b"}}, 3));
    EXPECT_EQ(WeightedDocids({{1, -5.0f}}), weighted_postings("a"));
    EXPECT_EQ(WeightedDocids({{1, 3.0f}}), weighted_postings("b"));
}

TEST_P(TensorPostingAttributeTest, weights_survive_save_and_load) {
    set_tensor(1, sparse({{"a", 1.5}, {"b", -2}}));
    set_tensor(3, sparse({{"a", 0.25}}));
    save_and_load();
    EXPECT_EQ(WeightedDocids({{1, 1.5f}, {3, 0.25f}}), weighted_postings("a"));
    EXPECT_EQ(WeightedDocids({{1, -2.0f}}), weighted_postings("b"));
}

TEST(TensorPostingAttributeFactoryTest, unsupported_tensor_types_are_rejected) {
    for (const auto* type_spec : {"tensor(x{},y{})", "tensor(x{},y[2])", "tensor(x[2])"}) {
        SCOPED_TRACE(type_spec);
        EXPECT_THROW(DirectTensorPostingAttribute("a", make_config(type_spec)), vespalib::IllegalArgumentException);
        EXPECT_THROW(SerializedTensorPostingAttribute("a", make_config(type_spec, false)),
                     vespalib::IllegalArgumentException);
        for (bool fast_search : {true, false}) {
            EXPECT_THROW(AttributeFactory::createAttribute("b", make_config(type_spec, fast_search)),
                         vespalib::IllegalArgumentException);
        }
    }
}

TEST(TensorPostingAttributeFactoryTest, attribute_class_depends_on_fast_search) {
    auto direct = AttributeFactory::createAttribute("b", make_config("tensor(x{})", true));
    EXPECT_TRUE(std::dynamic_pointer_cast<DirectTensorPostingAttribute>(direct));
    auto serialized = AttributeFactory::createAttribute("b", make_config("tensor(x{})", false));
    EXPECT_TRUE(std::dynamic_pointer_cast<SerializedTensorPostingAttribute>(serialized));
}

TEST(TensorPostingAttributeFactoryTest, factory_rejects_flag_for_non_tensor) {
    Config cfg(BasicType::INT32, CollectionType::SINGLE, true);
    cfg.set_tensor_label_postings(true);
    EXPECT_THROW(AttributeFactory::createAttribute("b", cfg), vespalib::IllegalArgumentException);
}

TEST_P(TensorPostingAttributeTest, estimated_save_size_after_load_includes_postings) {
    // Long labels make the size on disk factor big enough to not be clamped
    const std::string long_prefix(100, 'x');
    for (uint32_t docid = 1; docid < 2000; ++docid) {
        set_tensor(docid, sparse({{long_prefix + "a", 1},
                                  {long_prefix + "b" + std::to_string(docid % 100), 2},
                                  {long_prefix + "c" + std::to_string(docid), 3}}));
    }
    save_and_load();
    double size_on_disk = _attr->size_on_disk();
    double estimate = _attr->getEstimatedSaveByteSize();
    EXPECT_NEAR(size_on_disk, estimate, size_on_disk * 0.01);
}

INSTANTIATE_TEST_SUITE_P(FastSearch, TensorPostingAttributeTest, ::testing::Bool(),
                         [](const auto& param_info) { return param_info.param ? "direct" : "serialized"; });

GTEST_MAIN_RUN_ALL_TESTS()
