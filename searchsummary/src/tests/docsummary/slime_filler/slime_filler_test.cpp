// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/check_require.h>
#include <vespa/document/base/documentid.h>
#include <vespa/document/datatype/documenttype.h>
#include <vespa/document/datatype/referencedatatype.h>
#include <vespa/document/datatype/tensor_data_type.h>
#include <vespa/document/fieldvalue/arrayfieldvalue.h>
#include <vespa/document/fieldvalue/boolfieldvalue.h>
#include <vespa/document/fieldvalue/bytefieldvalue.h>
#include <vespa/document/fieldvalue/doublefieldvalue.h>
#include <vespa/document/fieldvalue/floatfieldvalue.h>
#include <vespa/document/fieldvalue/intfieldvalue.h>
#include <vespa/document/fieldvalue/longfieldvalue.h>
#include <vespa/document/fieldvalue/predicatefieldvalue.h>
#include <vespa/document/fieldvalue/rawfieldvalue.h>
#include <vespa/document/fieldvalue/referencefieldvalue.h>
#include <vespa/document/fieldvalue/shortfieldvalue.h>
#include <vespa/document/fieldvalue/stringfieldvalue.h>
#include <vespa/document/fieldvalue/structfieldvalue.h>
#include <vespa/document/fieldvalue/tensorfieldvalue.h>
#include <vespa/document/fieldvalue/weightedsetfieldvalue.h>
#include <vespa/document/predicate/predicate.h>
#include <vespa/document/repo/fixedtyperepo.h>
#include <vespa/document/repo/newconfigbuilder.h>
#include <vespa/eval/eval/simple_value.h>
#include <vespa/eval/eval/tensor_spec.h>
#include <vespa/eval/eval/value.h>
#include <vespa/eval/eval/value_codec.h>
#include <vespa/searchsummary/docsummary/i_string_field_converter.h>
#include <vespa/searchsummary/docsummary/resultconfig.h>
#include <vespa/searchsummary/docsummary/slime_filler.h>
#include <vespa/searchsummary/docsummary/slime_filler_filter.h>
#include <vespa/vespalib/data/simple_buffer.h>
#include <vespa/vespalib/data/slime/binary_format.h>
#include <vespa/vespalib/data/slime/json_format.h>
#include <vespa/vespalib/data/slime/slime.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/objects/nbostream.h>
#include <vespa/vespalib/stllike/asciistream.h>

using document::ArrayFieldValue;
using document::BoolFieldValue;
using document::ByteFieldValue;
using document::DataType;
using document::Document;
using document::DocumentId;
using document::DocumentType;
using document::DocumentTypeRepo;
using document::DoubleFieldValue;
using document::Field;
using document::FieldValue;
using document::FloatFieldValue;
using document::IntFieldValue;
using document::LongFieldValue;
using document::MapFieldValue;
using document::Predicate;
using document::PredicateFieldValue;
using document::RawFieldValue;
using document::ReferenceDataType;
using document::ReferenceFieldValue;
using document::ShortFieldValue;
using document::StringFieldValue;
using document::StructDataType;
using document::StructFieldValue;
using document::TensorDataType;
using document::TensorFieldValue;
using document::WeightedSetFieldValue;
using search::common::ElementIds;
using search::docsummary::IStringFieldConverter;
using search::docsummary::ResultConfig;
using search::docsummary::SlimeFiller;
using search::docsummary::SlimeFillerFilter;
using vespalib::Memory;
using vespalib::SimpleBuffer;
using vespalib::Slime;
using vespalib::eval::SimpleValue;
using vespalib::eval::TensorSpec;
using vespalib::eval::Value;
using vespalib::eval::ValueType;
using vespalib::slime::Cursor;
using vespalib::slime::JsonFormat;
using vespalib::slime::SlimeInserter;

namespace {

std::unique_ptr<Value> make_tensor(const TensorSpec& spec) {
    return SimpleValue::from_spec(spec);
}

std::string slime_to_string(const Slime& slime) {
    SimpleBuffer buf;
    JsonFormat::encode(slime, buf, true);
    return buf.get().make_string();
}

std::string make_slime_data_string(std::string_view data) {
    Slime         slime;
    SlimeInserter inserter(slime);
    inserter.insertData({data});
    return slime_to_string(slime);
}

std::string make_slime_tensor_string(const Value& value) {
    vespalib::nbostream s;
    encode_value(value, s);
    return make_slime_data_string({s.peek(), s.size()});
}

DocumenttypesConfig get_document_types_config() {
    using namespace document::new_config_builder;
    NewConfigBuilder builder;
    const int        ref_target_doctype_id = 1234;
    constexpr int    nested_type_id = 1235;

    auto& target_doc = builder.document("target_dummy_document", ref_target_doctype_id);

    auto& main_doc = builder.document("indexingdocument", 42);

    // Create nested struct (self-referential)
    auto nested_ref = main_doc.createStruct("nested")
                          .setId(nested_type_id)
                          .addField("a", builder.intTypeRef())
                          .addField("b", builder.intTypeRef())
                          .addField("c", builder.intTypeRef())
                          .ref();

    // Add self-referential fields to nested struct
    builder.registerStructField(nested_ref, "d", nested_ref);
    builder.registerStructField(nested_ref, "e", nested_ref);
    builder.registerStructField(nested_ref, "f", nested_ref);

    auto chunk_ref = main_doc.createStruct("chunk")
                         .addField("id", builder.intTypeRef())
                         .addField("text", builder.stringTypeRef())
                         .addField("title", builder.stringTypeRef())
                         .ref();

    // Create reference type
    auto ref_type = main_doc.referenceType(target_doc.idx());

    // Add all fields to main document
    // NOTE: position type is NOT defined here - it will use the built-in PositionDataType
    main_doc.addField("string_array", main_doc.createArray(builder.stringTypeRef()).ref())
        .addField("string_wset", main_doc.createWset(builder.stringTypeRef()).ref())
        .addField("string_map", main_doc.createMap(builder.stringTypeRef(), builder.stringTypeRef()).ref())
        .addField("nested", nested_ref)
        .addField("nested_array", main_doc.createArray(nested_ref).ref())
        .addField("nested_map", main_doc.createMap(builder.stringTypeRef(), nested_ref).ref())
        .addField("chunk_array", main_doc.createArray(chunk_ref).ref())
        .addField("ref", ref_type);

    return builder.config();
}

class MockStringFieldConverter : public IStringFieldConverter {
    std::vector<std::string> _result;
    bool                     _render_wset_as_array;
    bool                     _insert;

public:
    MockStringFieldConverter(bool render_wset_as_array, bool insert)
        : IStringFieldConverter(), _result(), _render_wset_as_array(render_wset_as_array), _insert(insert) {}
    ~MockStringFieldConverter() override = default;
    void convert(const document::StringFieldValue& input, vespalib::slime::Inserter& inserter) override {
        _result.emplace_back(input.getValueRef());
        if (_insert) {
            inserter.insertString(Memory(input.getValueRef()));
        }
    }
    const std::vector<std::string>& get_result() const noexcept { return _result; }
    bool render_weighted_set_as_array() const override { return _render_wset_as_array; }
};

} // namespace

class SlimeFillerTest : public testing::Test {
protected:
    std::shared_ptr<const DocumentTypeRepo> _repo;
    const DocumentType*                     _document_type;

    SlimeFillerTest();
    ~SlimeFillerTest() override;
    const DataType& get_data_type(const std::string& name) const;
    const ReferenceDataType& get_as_ref_type(const std::string& name) const;
    ArrayFieldValue make_array();
    ArrayFieldValue make_empty_array();
    WeightedSetFieldValue make_weighted_set();
    WeightedSetFieldValue make_empty_weighted_set();
    MapFieldValue make_map();
    MapFieldValue make_empty_map();
    StructFieldValue make_nested_value(int i);
    void expect_insert(const std::string& exp, const FieldValue& fv, const std::vector<uint32_t>* matching_elems);
    void expect_insert(const std::string& exp, const FieldValue& fv);
    void expect_insert_filtered(const std::string& exp, const FieldValue& fv,
                                const std::vector<uint32_t>& matching_elems);
    void expect_insert(const std::string& exp, const FieldValue& fv, SlimeFillerFilter& filter);
    void expect_insert_callback(const std::vector<std::string>& exp, const FieldValue& fv);
    // Following 4 member functions tests static member functions in SlimeFiller
    void expect_insert_summary_field(const std::string& exp, const FieldValue& fv);
    void expect_insert_summary_field_with_filter(const std::string& exp, const FieldValue& fv,
                                                 const std::vector<uint32_t>& matching_elems);
    void expect_insert_summary_field_with_field_filter(const std::string& exp, const FieldValue& fv,
                                                       const SlimeFillerFilter* filter);
    void expect_insert_juniper_field(const std::vector<std::string>& exp, const std::string& exp_slime,
                                     const FieldValue& fv);
    void expect_insert_summary_field_with_converter(const std::vector<std::string>& exp, const std::string& exp_slime,
                                                    const FieldValue& fv, MockStringFieldConverter& converter);
};

SlimeFillerTest::SlimeFillerTest()
    : testing::Test(),
      _repo(std::make_unique<DocumentTypeRepo>(get_document_types_config())),
      _document_type(_repo->getDocumentType("indexingdocument")) {
}

SlimeFillerTest::~SlimeFillerTest() = default;

const DataType& SlimeFillerTest::get_data_type(const std::string& name) const {
    const DataType* type = _repo->getDataType(*_document_type, name);
    CHECK(type != nullptr);
    return *type;
}

const ReferenceDataType& SlimeFillerTest::get_as_ref_type(const std::string& name) const {
    return dynamic_cast<const ReferenceDataType&>(get_data_type(name));
}

ArrayFieldValue SlimeFillerTest::make_array() {
    ArrayFieldValue array(get_data_type("Array<String>"));
    array.add(StringFieldValue("foo"));
    array.add(StringFieldValue("bar"));
    array.add(StringFieldValue("baz"));
    return array;
}

ArrayFieldValue SlimeFillerTest::make_empty_array() {
    ArrayFieldValue array(get_data_type("Array<String>"));
    return array;
}

WeightedSetFieldValue SlimeFillerTest::make_weighted_set() {
    WeightedSetFieldValue wset(get_data_type("WeightedSet<String>"));
    wset.add(StringFieldValue("foo"), 2);
    wset.add(StringFieldValue("bar"), 4);
    wset.add(StringFieldValue("baz"), 6);
    return wset;
}

WeightedSetFieldValue SlimeFillerTest::make_empty_weighted_set() {
    WeightedSetFieldValue wset(get_data_type("WeightedSet<String>"));
    return wset;
}

MapFieldValue SlimeFillerTest::make_map() {
    MapFieldValue map(get_data_type("Map<String,String>"));
    map.put(StringFieldValue("key1"), StringFieldValue("value1"));
    map.put(StringFieldValue("key2"), StringFieldValue("value2"));
    map.put(StringFieldValue("key3"), StringFieldValue("value3"));
    return map;
}

MapFieldValue SlimeFillerTest::make_empty_map() {
    MapFieldValue map(get_data_type("Map<String,String>"));
    return map;
}

StructFieldValue SlimeFillerTest::make_nested_value(int i) {
    StructFieldValue nested(get_data_type("nested"));
    StructFieldValue nested2(get_data_type("nested"));
    nested.setValue("a", IntFieldValue(42 + 100 * i));
    nested.setValue("b", IntFieldValue(44 + 100 * i));
    nested.setValue("c", IntFieldValue(46 + 100 * i));
    nested2.setValue("a", IntFieldValue(62 + 100 * i));
    nested2.setValue("c", IntFieldValue(66 + 100 * i));
    nested.setValue("d", nested2);
    nested.setValue("f", nested2);
    return nested;
}

void SlimeFillerTest::expect_insert(const std::string& exp, const FieldValue& fv,
                                    const std::vector<uint32_t>* matching_elems) {
    Slime         slime;
    SlimeInserter inserter(slime);
    SlimeFiller filler(inserter, matching_elems != nullptr ? ElementIds(*matching_elems) : ElementIds::select_all());
    fv.accept(filler);
    auto act = slime_to_string(slime);
    EXPECT_EQ(exp, act);
}

void SlimeFillerTest::expect_insert_filtered(const std::string& exp, const FieldValue& fv,
                                             const std::vector<uint32_t>& matching_elems) {
    expect_insert(exp, fv, &matching_elems);
}

void SlimeFillerTest::expect_insert(const std::string& exp, const FieldValue& fv) {
    expect_insert(exp, fv, nullptr);
}

void SlimeFillerTest::expect_insert(const std::string& exp, const FieldValue& fv, SlimeFillerFilter& filter) {
    Slime         slime;
    SlimeInserter inserter(slime);
    SlimeFiller   filler(inserter, ElementIds::select_all(), nullptr, filter.begin());
    fv.accept(filler);
    auto act = slime_to_string(slime);
    EXPECT_EQ(exp, act);
}

void SlimeFillerTest::expect_insert_callback(const std::vector<std::string>& exp, const FieldValue& fv) {
    Slime                    slime;
    SlimeInserter            inserter(slime);
    MockStringFieldConverter converter(false, false);
    SlimeFiller              filler(inserter, ElementIds::select_all(), &converter, SlimeFillerFilter::all());
    fv.accept(filler);
    auto act_null = slime_to_string(slime);
    EXPECT_EQ("null", act_null);
    auto act = converter.get_result();
    EXPECT_EQ(exp, act);
}

void SlimeFillerTest::expect_insert_summary_field(const std::string& exp, const FieldValue& fv) {
    Slime         slime;
    SlimeInserter inserter(slime);
    SlimeFiller::insert_summary_field(fv, ElementIds::select_all(), inserter);
    auto act = slime_to_string(slime);
    EXPECT_EQ(exp, act);
}

void SlimeFillerTest::expect_insert_summary_field_with_filter(const std::string& exp, const FieldValue& fv,
                                                              const std::vector<uint32_t>& matching_elems) {
    Slime         slime;
    SlimeInserter inserter(slime);
    SlimeFiller::insert_summary_field(fv, ElementIds(matching_elems), inserter);
    auto act = slime_to_string(slime);
    EXPECT_EQ(exp, act);
}

void SlimeFillerTest::expect_insert_summary_field_with_field_filter(const std::string& exp, const FieldValue& fv,
                                                                    const SlimeFillerFilter* filter) {
    Slime         slime;
    SlimeInserter inserter(slime);
    SlimeFiller::insert_summary_field_with_field_filter(fv, ElementIds::select_all(), inserter, nullptr, filter);
    auto act = slime_to_string(slime);
    EXPECT_EQ(exp, act);
}

void SlimeFillerTest::expect_insert_juniper_field(const std::vector<std::string>& exp, const std::string& exp_slime,
                                                  const FieldValue& fv) {
    Slime                    slime;
    SlimeInserter            inserter(slime);
    MockStringFieldConverter converter(false, false);
    SlimeFiller::insert_juniper_field(fv, ElementIds::select_all(), inserter, converter);
    auto act_slime = slime_to_string(slime);
    EXPECT_EQ(exp_slime, act_slime);
    auto act = converter.get_result();
    EXPECT_EQ(exp, act);
}

void SlimeFillerTest::expect_insert_summary_field_with_converter(const std::vector<std::string>& exp,
                                                                 const std::string& exp_slime, const FieldValue& fv,
                                                                 MockStringFieldConverter& converter) {
    Slime         slime;
    SlimeInserter inserter(slime);
    SlimeFiller::insert_summary_field(fv, ElementIds::select_all(), inserter, &converter);
    auto act_slime = slime_to_string(slime);
    EXPECT_EQ(exp_slime, act_slime);
    auto act = converter.get_result();
    EXPECT_EQ(exp, act);
}

TEST_F(SlimeFillerTest, insert_primitive_values) {
    {
        SCOPED_TRACE("int");
        expect_insert("42", IntFieldValue(42));
    }
    {
        SCOPED_TRACE("long");
        expect_insert("84", LongFieldValue(84));
    }
    {
        SCOPED_TRACE("short");
        expect_insert("21", ShortFieldValue(21));
    }
    {
        SCOPED_TRACE("byte");
        expect_insert("11", ByteFieldValue(11));
    }
    {
        SCOPED_TRACE("double");
        expect_insert("1.5", DoubleFieldValue(1.5));
    }
    {
        SCOPED_TRACE("float");
        expect_insert("2.5", FloatFieldValue(2.5f));
    }
    {
        SCOPED_TRACE("bool");
        expect_insert("false", BoolFieldValue(false));
        expect_insert("true", BoolFieldValue(true));
    }
}

TEST_F(SlimeFillerTest, insert_string) {
    {
        SCOPED_TRACE("plain string");
        expect_insert(R"("Foo Bar Baz")", StringFieldValue("Foo Bar Baz"));
    }
    {
        SCOPED_TRACE("empty string");
        expect_insert(R"("")", StringFieldValue());
    }
}

TEST_F(SlimeFillerTest, insert_raw) {
    {
        SCOPED_TRACE("normal raw");
        expect_insert(make_slime_data_string("data"), RawFieldValue("data"));
    }
    {
        SCOPED_TRACE("empty raw");
        expect_insert(R"("0x")", RawFieldValue());
    }
}

TEST_F(SlimeFillerTest, insert_position) {
    {
        SCOPED_TRACE("normal position");
        StructFieldValue position(get_data_type("position"));
        position.setValue("x", IntFieldValue(500000));
        position.setValue("y", IntFieldValue(750000));
        expect_insert(R"({"lat":0.75,"lng":0.5})", position);
    }
    {
        SCOPED_TRACE("partial position");
        StructFieldValue position(get_data_type("position"));
        position.setValue("x", IntFieldValue(500000));
        expect_insert(R"({"x":500000})", position);
    }
    {
        SCOPED_TRACE("empty position");
        StructFieldValue position(get_data_type("position"));
        expect_insert("{}", position);
    }
}

TEST_F(SlimeFillerTest, insert_predicate) {
    auto    input = std::make_unique<Slime>();
    Cursor& obj = input->setObject();
    obj.setLong(Predicate::NODE_TYPE, Predicate::TYPE_FEATURE_SET);
    obj.setString(Predicate::KEY, "foo");
    Cursor& arr = obj.setArray(Predicate::SET);
    arr.addString("bar");
    PredicateFieldValue value(std::move(input));
    expect_insert(R"("'foo' in ['bar']\n")", value);
}

TEST_F(SlimeFillerTest, insert_tensor) {
    TensorDataType   data_type(ValueType::from_spec("tensor(x{},y{})"));
    TensorFieldValue value(data_type);
    value = make_tensor(TensorSpec("tensor(x{},y{})").add({{"x", "4"}, {"y", "5"}}, 7));
    expect_insert(make_slime_tensor_string(*value.getAsTensorPtr()), value);
    expect_insert(R"("0x")", TensorFieldValue());
}

TEST_F(SlimeFillerTest, insert_reference) {
    {
        SCOPED_TRACE("normal reference");
        ReferenceFieldValue value(get_as_ref_type("Reference<target_dummy_document>"),
                                  DocumentId("id:ns:target_dummy_document::foo"));
        expect_insert(R"("id:ns:target_dummy_document::foo")", value);
    }
    {
        SCOPED_TRACE("empty reference");
        ReferenceFieldValue value(get_as_ref_type("Reference<target_dummy_document>"));
        expect_insert(R"("")", value);
    }
}

TEST_F(SlimeFillerTest, insert_array) {
    auto array = make_array();
    expect_insert(R"(["foo","bar","baz"])", array);
}

TEST_F(SlimeFillerTest, insert_array_filtered) {
    auto array = make_array();
    expect_insert_filtered(R"(["foo","bar","baz"])", array, {0, 1, 2});
    expect_insert_filtered("null", array, {});
    expect_insert_filtered(R"(["foo"])", array, {0});
    expect_insert_filtered(R"(["bar"])", array, {1});
    expect_insert_filtered(R"(["baz"])", array, {2});
    expect_insert_filtered(R"(["foo","baz"])", array, {0, 2});
    expect_insert_filtered("null", array, {0, 1, 2, 3});
}

TEST_F(SlimeFillerTest, insert_weighted_set) {
    auto wset = make_weighted_set();
    expect_insert(R"([{"item":"foo","weight":2},{"item":"bar","weight":4},{"item":"baz","weight":6}])", wset);
}

TEST_F(SlimeFillerTest, insert_weighted_set_filtered) {
    auto wset = make_weighted_set();
    expect_insert_filtered(R"([{"item":"foo","weight":2},{"item":"bar","weight":4},{"item":"baz","weight":6}])", wset,
                           {0, 1, 2});
    expect_insert_filtered("null", wset, {});
    expect_insert_filtered(R"([{"item":"foo","weight":2}])", wset, {0});
    expect_insert_filtered(R"([{"item":"bar","weight":4}])", wset, {1});
    expect_insert_filtered(R"([{"item":"baz","weight":6}])", wset, {2});
    expect_insert_filtered(R"([{"item":"foo","weight":2},{"item":"baz","weight":6}])", wset, {0, 2});
    expect_insert_filtered("null", wset, {0, 1, 2, 3});
}

TEST_F(SlimeFillerTest, insert_map) {
    auto map = make_map();
    expect_insert(
        R"([{"key":"key1","value":"value1"},{"key":"key2","value":"value2"},{"key":"key3","value":"value3"}])", map);
}

TEST_F(SlimeFillerTest, insert_map_filtered) {
    auto map = make_map();
    expect_insert_filtered(
        R"([{"key":"key1","value":"value1"},{"key":"key2","value":"value2"},{"key":"key3","value":"value3"}])", map,
        {0, 1, 2});
    expect_insert_filtered("null", map, {});
    expect_insert_filtered(R"([{"key":"key1","value":"value1"}])", map, {0});
    expect_insert_filtered(R"([{"key":"key2","value":"value2"}])", map, {1});
    expect_insert_filtered(R"([{"key":"key3","value":"value3"}])", map, {2});
    expect_insert_filtered(R"([{"key":"key1","value":"value1"},{"key":"key3","value":"value3"}])", map, {0, 2});
    expect_insert_filtered("null", map, {0, 1, 2, 3});
}

TEST_F(SlimeFillerTest, insert_map_of_scalar_with_selected_sub_field) {
    auto              map = make_map();
    SlimeFillerFilter key_only;
    key_only.add("key");
    expect_insert(R"([{"key":"key1"},{"key":"key2"},{"key":"key3"}])", map, key_only);
    // The key of a map of scalar is an ordinary sub-field, left out when the filter does not include it.
    SlimeFillerFilter value_only;
    value_only.add("value");
    expect_insert(R"([{"value":"value1"},{"value":"value2"},{"value":"value3"}])", map, value_only);
}

TEST_F(SlimeFillerTest, insert_struct) {
    auto nested = make_nested_value(0);
    // Field order depends on assigned field ids, cf. document::Field::calculateIdV7(), and symbol insertion order in
    // slime
    expect_insert(R"({"f":{"c":66,"a":62},"c":46,"a":42,"b":44,"d":{"c":66,"a":62}})", nested);
    SlimeFillerFilter filter;
    filter.add("a").add("c").add("f.a").add("d");
    expect_insert(R"({"f":{"a":62},"a":42,"c":46,"d":{"a":62,"c":66}})", nested, filter);
}

TEST_F(SlimeFillerTest, insert_struct_array) {
    ArrayFieldValue array(get_data_type("Array<nested>"));
    for (int i = 0; i < 3; ++i) {
        array.add(make_nested_value(i));
    }
    expect_insert(
        R"([{"f":{"c":66,"a":62},"c":46,"a":42,"b":44,"d":{"c":66,"a":62}},{"f":{"c":166,"a":162},"c":146,"a":142,"b":144,"d":{"c":166,"a":162}},{"f":{"c":266,"a":262},"c":246,"a":242,"b":244,"d":{"c":266,"a":262}}])",
        array);
    SlimeFillerFilter filter;
    filter.add("a").add("c").add("f.a").add("d");
    expect_insert(
        R"([{"f":{"a":62},"a":42,"c":46,"d":{"a":62,"c":66}},{"f":{"a":162},"a":142,"c":146,"d":{"a":162,"c":166}},{"f":{"a":262},"a":242,"c":246,"d":{"a":262,"c":266}}])",
        array, filter);
}

TEST_F(SlimeFillerTest, insert_struct_map) {
    MapFieldValue map(get_data_type("Map<String,nested>"));
    for (int i = 0; i < 3; ++i) {
        vespalib::asciistream key;
        key << "key" << (i + 1);
        map.put(StringFieldValue(key.view()), make_nested_value(i));
    }
    expect_insert(
        R"([{"key":"key1","value":{"f":{"c":66,"a":62},"c":46,"a":42,"b":44,"d":{"c":66,"a":62}}},{"key":"key2","value":{"f":{"c":166,"a":162},"c":146,"a":142,"b":144,"d":{"c":166,"a":162}}},{"key":"key3","value":{"f":{"c":266,"a":262},"c":246,"a":242,"b":244,"d":{"c":266,"a":262}}}])",
        map);
    SlimeFillerFilter filter;
    filter.add("value.a").add("value.c").add("value.f.a").add("value.d");
    expect_insert(
        R"([{"key":"key1","value":{"f":{"a":62},"a":42,"c":46,"d":{"a":62,"c":66}}},{"key":"key2","value":{"f":{"a":162},"a":142,"c":146,"d":{"a":162,"c":166}}},{"key":"key3","value":{"f":{"a":262},"a":242,"c":246,"d":{"a":262,"c":266}}}])",
        map, filter);
    // The key of a map of struct is the key of the map, part of the output even when the filter, which
    // selects sub-fields of the value struct, does not mention it.
    SlimeFillerFilter one_value_field;
    one_value_field.add("value.a");
    expect_insert(
        R"([{"key":"key1","value":{"a":42}},{"key":"key2","value":{"a":142}},{"key":"key3","value":{"a":242}}])", map,
        one_value_field);
}

TEST_F(SlimeFillerTest, insert_string_with_callback) {
    std::string      exp("Foo Bar Baz");
    StringFieldValue plain_string(exp);
    expect_insert_callback({exp}, plain_string);
}

TEST_F(SlimeFillerTest, insert_summary_field) {
    expect_insert_summary_field(R"("Hello")", StringFieldValue("Hello"));
    expect_insert_summary_field("null", StringFieldValue(""));
    expect_insert_summary_field(R"(["foo","bar","baz"])", make_array());
    expect_insert_summary_field("null", make_empty_array());
    expect_insert_summary_field(R"([{"item":"foo","weight":2},{"item":"bar","weight":4},{"item":"baz","weight":6}])",
                                make_weighted_set());
    expect_insert_summary_field("null", make_empty_weighted_set());
    expect_insert_summary_field(
        R"([{"key":"key1","value":"value1"},{"key":"key2","value":"value2"},{"key":"key3","value":"value3"}])",
        make_map());
    expect_insert_summary_field("null", make_empty_map());
}

TEST_F(SlimeFillerTest, insert_summary_field_with_filter) {
    expect_insert_summary_field_with_filter(R"(["baz"])", make_array(), {2});
    expect_insert_summary_field_with_filter("null", make_empty_array(), {});
    expect_insert_summary_field_with_filter(R"([{"item":"baz","weight":6}])", make_weighted_set(), {2});
    expect_insert_summary_field_with_filter("null", make_empty_weighted_set(), {});
    expect_insert_summary_field_with_filter(R"([{"key":"key3","value":"value3"}])", make_map(), {2});
    expect_insert_summary_field_with_filter("null", make_empty_map(), {});
}

TEST_F(SlimeFillerTest, insert_summary_field_with_field_filter) {
    auto nested = make_nested_value(0);
    // Field order depends on assigned field ids, cf. document::Field::calculateIdV7(), and symbol insertion order in
    // slime
    expect_insert_summary_field_with_field_filter(R"({"f":{"c":66,"a":62},"c":46,"a":42,"b":44,"d":{"c":66,"a":62}})",
                                                  nested, nullptr);
    SlimeFillerFilter filter;
    filter.add("a").add("c").add("f.a").add("d");
    expect_insert_summary_field_with_field_filter(R"({"f":{"a":62},"a":42,"c":46,"d":{"a":62,"c":66}})", nested,
                                                  &filter);
}

TEST_F(SlimeFillerTest, insert_juniper_field) {
    expect_insert_juniper_field({"Hello"}, "null", StringFieldValue("Hello"));
    expect_insert_juniper_field({}, "null", StringFieldValue(""));
    expect_insert_juniper_field({"foo", "bar", "baz"}, "[]", make_array());
    expect_insert_juniper_field({}, "null", make_empty_array());
}

TEST_F(SlimeFillerTest, string_field_is_not_converted_for_weighted_set_rendering) {
    MockStringFieldConverter cvt_as_wset(false, true);
    expect_insert_summary_field_with_converter(
        {}, R"([{"item":"foo","weight":2},{"item":"bar","weight":4},{"item":"baz","weight":6}])", make_weighted_set(),
        cvt_as_wset);
}

TEST_F(SlimeFillerTest, string_converter_is_applied_to_map_values_but_not_to_keys) {
    MockStringFieldConverter converter(false, true);
    expect_insert_summary_field_with_converter(
        {"value1", "value2", "value3"},
        R"([{"key":"key1","value":"value1"},{"key":"key2","value":"value2"},{"key":"key3","value":"value3"}])",
        make_map(), converter);
}

TEST_F(SlimeFillerTest, string_converter_is_applied_to_selected_struct_fields) {
    ArrayFieldValue array(get_data_type("Array<chunk>"));
    for (int i = 0; i < 2; ++i) {
        StructFieldValue chunk(get_data_type("chunk"));
        chunk.setValue("id", IntFieldValue(i));
        chunk.setValue("text", StringFieldValue("text" + std::to_string(i)));
        chunk.setValue("title", StringFieldValue("title" + std::to_string(i)));
        array.add(chunk);
    }
    SlimeFillerFilter filter;
    filter.add("text");
    Slime                    slime;
    SlimeInserter            inserter(slime);
    MockStringFieldConverter converter(false, true);
    SlimeFiller::insert_summary_field_with_field_filter(array, ElementIds::select_all(), inserter, &converter,
                                                        &filter);
    EXPECT_EQ(R"([{"text":"text0"},{"text":"text1"}])", slime_to_string(slime));
    EXPECT_EQ((std::vector<std::string>{"text0", "text1"}), converter.get_result());
}

TEST_F(SlimeFillerTest, weighted_set_can_be_rendered_as_array) {
    MockStringFieldConverter cvt_as_array(true, true);
    expect_insert_summary_field_with_converter({"foo", "bar", "baz"}, R"(["foo","bar","baz"])", make_weighted_set(),
                                               cvt_as_array);
}

GTEST_MAIN_RUN_ALL_TESTS()
