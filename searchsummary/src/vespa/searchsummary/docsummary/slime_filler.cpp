// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "slime_filler.h"

#include "check_undefined_value_visitor.h"
#include "i_juniper_converter.h"
#include "i_string_field_converter.h"
#include "resultconfig.h"
#include "slime_filler_filter.h"

#include <vespa/check_require.h>
#include <vespa/document/datatype/mapdatatype.h>
#include <vespa/document/datatype/positiondatatype.h>
#include <vespa/document/fieldvalue/arrayfieldvalue.h>
#include <vespa/document/fieldvalue/boolfieldvalue.h>
#include <vespa/document/fieldvalue/bytefieldvalue.h>
#include <vespa/document/fieldvalue/doublefieldvalue.h>
#include <vespa/document/fieldvalue/floatfieldvalue.h>
#include <vespa/document/fieldvalue/intfieldvalue.h>
#include <vespa/document/fieldvalue/longfieldvalue.h>
#include <vespa/document/fieldvalue/mapfieldvalue.h>
#include <vespa/document/fieldvalue/predicatefieldvalue.h>
#include <vespa/document/fieldvalue/rawfieldvalue.h>
#include <vespa/document/fieldvalue/referencefieldvalue.h>
#include <vespa/document/fieldvalue/shortfieldvalue.h>
#include <vespa/document/fieldvalue/stringfieldvalue.h>
#include <vespa/document/fieldvalue/structfieldvalue.h>
#include <vespa/document/fieldvalue/tensorfieldvalue.h>
#include <vespa/document/fieldvalue/weightedsetfieldvalue.h>
#include <vespa/eval/eval/value_codec.h>
#include <vespa/vespalib/data/slime/slime.h>
#include <vespa/vespalib/objects/nbostream.h>
#include <vespa/vespalib/stllike/asciistream.h>

using document::AnnotationReferenceFieldValue;
using document::ArrayFieldValue;
using document::BoolFieldValue;
using document::ByteFieldValue;
using document::Document;
using document::DoubleFieldValue;
using document::FieldValue;
using document::FloatFieldValue;
using document::IntFieldValue;
using document::LongFieldValue;
using document::MapFieldValue;
using document::PredicateFieldValue;
using document::RawFieldValue;
using document::ReferenceFieldValue;
using document::ShortFieldValue;
using document::StringFieldValue;
using document::StructFieldValue;
using document::TensorFieldValue;
using document::WeightedSetFieldValue;
using search::common::ElementIds;
using vespalib::asciistream;
using vespalib::Memory;
using vespalib::slime::ArrayInserter;
using vespalib::slime::Cursor;
using vespalib::slime::Inserter;
using vespalib::slime::ObjectInserter;
using vespalib::slime::ObjectSymbolInserter;
using vespalib::slime::Symbol;

namespace search::docsummary {

namespace {

class MapFieldValueInserter {
private:
    Cursor&                     _array;
    Symbol                      _key_sym;
    Symbol                      _val_sym;
    bool                        _render_key;
    IStringFieldConverter*      _string_converter;
    SlimeFillerFilter::Iterator _filter;

public:
    MapFieldValueInserter(Inserter& parent_inserter, bool render_key, IStringFieldConverter* string_converter,
                          SlimeFillerFilter::Iterator filter)
        : _array(parent_inserter.insertArray()),
          _key_sym(_array.resolve("key")),
          _val_sym(_array.resolve("value")),
          _render_key(render_key),
          _string_converter(string_converter),
          _filter(filter) {}
    void insert_entry(const FieldValue& key, const FieldValue& value) {
        Cursor& c = _array.addObject();
        if (_render_key) {
            ObjectSymbolInserter ki(c, _key_sym);
            SlimeFiller          key_conv(ki);

            key.accept(key_conv);
        }
        if (_filter.should_render()) {
            ObjectSymbolInserter vi(c, _val_sym);
            SlimeFiller          val_conv(vi, ElementIds::select_all(), _string_converter, _filter);
            value.accept(val_conv);
        }
    }
};

} // namespace

SlimeFiller::SlimeFiller(Inserter& inserter)
    : _inserter(inserter),
      _selected_elements(ElementIds::select_all()),
      _string_converter(nullptr),
      _filter(SlimeFillerFilter::all()) {
}

SlimeFiller::SlimeFiller(Inserter& inserter, ElementIds selected_elements)
    : _inserter(inserter),
      _selected_elements(selected_elements),
      _string_converter(nullptr),
      _filter(SlimeFillerFilter::all()) {
}

SlimeFiller::SlimeFiller(Inserter& inserter, ElementIds selected_elements, IStringFieldConverter* string_converter,
                         SlimeFillerFilter::Iterator filter)
    : _inserter(inserter),
      _selected_elements(selected_elements),
      _string_converter(string_converter),
      _filter(filter) {
}

SlimeFiller::~SlimeFiller() = default;

void SlimeFiller::visit(const AnnotationReferenceFieldValue& v) {
    (void)v;
    Cursor& c = _inserter.insertObject();
    Memory  key("error");
    Memory  val("cannot convert from annotation reference field");
    c.setString(key, val);
}

void SlimeFiller::visit(const Document& v) {
    (void)v;
    Cursor& c = _inserter.insertObject();
    Memory  key("error");
    Memory  val("cannot convert from field of type document");
    c.setString(key, val);
}

void SlimeFiller::visit(const MapFieldValue& v) {
    if (empty_or_empty_after_filtering(v)) {
        return;
    }
    // For a map of struct the key is the structural key of the map and always part of the output, with a
    // struct field selection applying to the sub-fields of the value struct, "value.<name>". For a map of
    // scalar both "key" and "value" are ordinary sub-fields which a selection may leave out. This is the
    // same split as the one indexed search makes, cf.
    // StructFieldsResolver::apply_struct_field_selection().
    const auto*           map_type = v.getDataType()->cast_map();
    bool                  value_is_struct = (map_type != nullptr) && map_type->getValueType().isStructured();
    bool                  render_key = value_is_struct || _filter.check_field("key").should_render();
    // The converter is applied to the values, while the keys are always rendered as they are.
    MapFieldValueInserter map_inserter(_inserter, render_key, _string_converter, _filter.check_field("value"));
    if (filter_matching_elements()) {
        CHECK(v.has_no_erased_keys());
        for (uint32_t id_to_keep : _selected_elements) {
            auto entry = v[id_to_keep];
            map_inserter.insert_entry(*entry.first, *entry.second);
        }
    } else {
        for (const auto& entry : v) {
            map_inserter.insert_entry(*entry.first, *entry.second);
        }
    }
}

void SlimeFiller::visit(const ArrayFieldValue& value) {
    if (empty_or_empty_after_filtering(value)) {
        return;
    }
    Cursor&       a = _inserter.insertArray();
    ArrayInserter ai(a);
    SlimeFiller   conv(ai, ElementIds::select_all(), _string_converter, _filter);
    if (filter_matching_elements()) {
        for (uint32_t id_to_keep : _selected_elements) {
            value[id_to_keep].accept(conv);
        }
    } else {
        for (const FieldValue& fv : value) {
            fv.accept(conv);
        }
    }
}

void SlimeFiller::visit(const StringFieldValue& value) {
    if (_string_converter != nullptr) {
        _string_converter->convert(value, _inserter);
    } else {
        _inserter.insertString(Memory(value.getValueRef()));
    }
}

void SlimeFiller::visit(const IntFieldValue& value) {
    int32_t v = value.getValue();
    _inserter.insertLong(v);
}

void SlimeFiller::visit(const LongFieldValue& value) {
    int64_t v = value.getValue();
    _inserter.insertLong(v);
}

void SlimeFiller::visit(const ShortFieldValue& value) {
    int16_t v = value.getValue();
    _inserter.insertLong(v);
}

void SlimeFiller::visit(const ByteFieldValue& value) {
    int8_t v = value.getAsByte();
    _inserter.insertLong(v);
}

void SlimeFiller::visit(const BoolFieldValue& value) {
    bool v = value.getValue();
    _inserter.insertBool(v);
}

void SlimeFiller::visit(const DoubleFieldValue& value) {
    double v = value.getValue();
    _inserter.insertDouble(v);
}

void SlimeFiller::visit(const FloatFieldValue& value) {
    float v = value.getValue();
    _inserter.insertDouble(v);
}

void SlimeFiller::visit(const PredicateFieldValue& value) {
    _inserter.insertString(value.toString());
}

void SlimeFiller::visit(const RawFieldValue& value) {
    _inserter.insertData(Memory(value.getAsRaw()));
}

void SlimeFiller::visit(const StructFieldValue& value) {
    if (value.getDataType() == &document::PositionDataType::getInstance()) {
        auto xv = value.getValue("x");
        auto yv = value.getValue("y");
        if (xv && yv) {
            Cursor& c = _inserter.insertObject();
            c.setDouble("lat", double(yv->getAsInt()) / 1.0e6);
            c.setDouble("lng", double(xv->getAsInt()) / 1.0e6);
            return;
        }
    }
    Cursor& c = _inserter.insertObject();
    for (StructFieldValue::const_iterator itr = value.begin(); itr != value.end(); ++itr) {
        auto& name = itr.field().getName();
        auto  sub_filter = _filter.check_field(name);
        if (sub_filter.should_render()) {
            Memory         keymem(name);
            ObjectInserter vi(c, keymem);
            SlimeFiller    conv(vi, ElementIds::select_all(), _string_converter, sub_filter);
            FieldValue::UP nextValue(value.getValue(itr.field()));
            (*nextValue).accept(conv);
        }
    }
}

void SlimeFiller::visit(const WeightedSetFieldValue& value) {
    if (empty_or_empty_after_filtering(value)) {
        return;
    }
    bool     render_as_array = _string_converter != nullptr && _string_converter->render_weighted_set_as_array();
    Cursor&  a = _inserter.insertArray();
    Symbol   isym = a.resolve("item");
    Symbol   wsym = a.resolve("weight");
    auto     matching_elements_itr = _selected_elements.begin();
    auto     matching_elements_itr_end = _selected_elements.end();
    uint32_t idx = 0;
    for (const auto& entry : value) {
        if (filter_matching_elements()) {
            if (matching_elements_itr == matching_elements_itr_end || idx < *matching_elements_itr) {
                ++idx;
                continue;
            }
            ++matching_elements_itr;
        }
        if (render_as_array) {
            ArrayInserter ai(a);
            SlimeFiller   conv(ai, ElementIds::select_all(), _string_converter, SlimeFillerFilter::all());
            entry.first->accept(conv);
        } else {
            Cursor&              o = a.addObject();
            ObjectSymbolInserter ki(o, isym);
            SlimeFiller          conv(ki);
            entry.first->accept(conv);
            int weight = static_cast<const IntFieldValue&>(*entry.second).getValue();
            o.setLong(wsym, weight);
        }
        ++idx;
    }
}

void SlimeFiller::visit(const TensorFieldValue& value) {
    const auto*         tensor = value.getAsTensorPtr();
    vespalib::nbostream s;
    if (tensor) {
        encode_value(*tensor, s);
    }
    _inserter.insertData(vespalib::Memory(s.peek(), s.size()));
}

void SlimeFiller::visit(const ReferenceFieldValue& value) {
    _inserter.insertString(Memory(value.hasValidDocumentId() ? value.getDocumentId().toString() : std::string()));
}

void SlimeFiller::insert_summary_field(const FieldValue& value, ElementIds selected_elements,
                                       vespalib::slime::Inserter& inserter, IStringFieldConverter* converter) {
    CheckUndefinedValueVisitor check_undefined;
    value.accept(check_undefined);
    if (!check_undefined.is_undefined()) {
        SlimeFiller visitor(inserter, selected_elements, converter, SlimeFillerFilter::all());
        value.accept(visitor);
    }
}

void SlimeFiller::insert_summary_field_with_field_filter(const document::FieldValue& value,
                                                         ElementIds                  selected_elements,
                                                         vespalib::slime::Inserter&  inserter,
                                                         IStringFieldConverter*      converter,
                                                         const SlimeFillerFilter*    filter) {
    CheckUndefinedValueVisitor check_undefined;
    value.accept(check_undefined);
    if (!check_undefined.is_undefined()) {
        SlimeFiller visitor(inserter, selected_elements, converter,
                            (filter != nullptr) ? filter->begin() : SlimeFillerFilter::all());
        value.accept(visitor);
    }
}

void SlimeFiller::insert_juniper_field(const document::FieldValue& value, ElementIds selected_elements,
                                       vespalib::slime::Inserter& inserter, IStringFieldConverter& converter) {
    CheckUndefinedValueVisitor check_undefined;
    value.accept(check_undefined);
    if (!check_undefined.is_undefined()) {
        SlimeFiller visitor(inserter, selected_elements, &converter, SlimeFillerFilter::all());
        value.accept(visitor);
    }
}

} // namespace search::docsummary
