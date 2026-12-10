// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "labeled_blueprint.h"

#include "bm25_utils.h"
#include "constant_tensor_executor.h"
#include "utils.h"

#include <vespa/document/datatype/positiondatatype.h>
#include <vespa/eval/eval/fast_value.h>
#include <vespa/eval/eval/value_type_spec.h>
#include <vespa/searchlib/common/geo_location_spec.h>
#include <vespa/searchlib/fef/feature_type.h>
#include <vespa/searchlib/fef/fieldinfo.h>
#include <vespa/searchlib/fef/iindexenvironment.h>
#include <vespa/searchlib/fef/iqueryenvironment.h>
#include <vespa/searchlib/fef/itermdata.h>
#include <vespa/searchlib/fef/itermfielddata.h>
#include <vespa/searchlib/fef/match_data_details.h>
#include <vespa/vespalib/util/stash.h>

#include <algorithm>
#include <array>
#include <limits>
#include <map>
#include <set>
#include <string_view>

namespace search::features {

using fef::Blueprint;
using fef::FeatureExecutor;
using fef::FeatureType;
using fef::FieldInfo;
using fef::FieldType;
using fef::IllegalHandle;
using fef::ITermData;
using fef::ITermFieldData;
using fef::ITermFieldRangeAdapter;
using fef::MatchDataDetails;
using vespalib::Trinary;
using vespalib::eval::CellType;
using vespalib::eval::FastValueBuilderFactory;
using vespalib::eval::ValueType;

namespace {

using document::PositionDataType;

// The names of the zcurve attributes searched by the geo locations of the query. A position field is searched
// through its zcurve attribute; this tells that attribute apart from an ordinary field whose name happens to
// have the same suffix.
std::set<std::string, std::less<>> geo_location_fields(const fef::IQueryEnvironment& env) {
    std::set<std::string, std::less<>> result;
    for (const auto* spec : env.getAllLocations()) {
        const std::string& name = spec->field_name;
        result.insert(PositionDataType::isZCurveFieldName(name) ? name : PositionDataType::getZCurveFieldName(name));
    }
    return result;
}

// The label of a field in the fields dimension: the zcurve attribute of a position field is labeled with
// the name of the position field.
std::string_view field_label(const FieldInfo& info, const std::set<std::string, std::less<>>& geo_fields) {
    const std::string& name = info.name();
    if (geo_fields.contains(name)) {
        return PositionDataType::cutZCurveFieldName(name);
    }
    return name;
}

std::string_view trim(std::string_view str) {
    auto is_space = [](char c) { return c == ' ' || c == '\t' || c == '\n' || c == '\r'; };
    while (!str.empty() && is_space(str.front())) {
        str.remove_prefix(1);
    }
    while (!str.empty() && is_space(str.back())) {
        str.remove_suffix(1);
    }
    return str;
}

// Split a label on ',', removing whitespace around each part.
std::vector<std::string_view> split_label(std::string_view label) {
    std::vector<std::string_view> parts;
    for (size_t pos = 0;;) {
        size_t comma = label.find(',', pos);
        if (comma == std::string_view::npos) {
            parts.push_back(trim(label.substr(pos)));
            return parts;
        }
        parts.push_back(trim(label.substr(pos, comma - pos)));
        pos = comma + 1;
    }
}

// Slots for the logical dimensions, before sorting them by name.
constexpr size_t field_slot = LabeledBlueprint::max_label_parts;
constexpr size_t elem_slot = field_slot + 1;

} // namespace

LabeledBlueprint::LabeledBlueprint()
    : Blueprint("labeled"),
      _variant(Variant::ITEM),
      _field(nullptr),
      _wrappers_only(false),
      _position_field(false),
      _num_label_parts(0),
      _label_pos(),
      _field_pos(),
      _elem_pos(),
      _num_dims(0),
      _bm25_fields(),
      _bm25_field_by_id(),
      _value_type(ValueType::error_type()),
      _empty_output() {
}

LabeledBlueprint::~LabeledBlueprint() = default;

void LabeledBlueprint::visitDumpFeatures(const fef::IIndexEnvironment&, fef::IDumpFeatureVisitor&) const {
}

Blueprint::UP LabeledBlueprint::createInstance() const {
    return std::make_unique<LabeledBlueprint>();
}

fef::ParameterDescriptions LabeledBlueprint::getDescriptions() const {
    return fef::ParameterDescriptions().desc().string().string().repeat();
}

bool LabeledBlueprint::setup(const fef::IIndexEnvironment& env, const fef::ParameterList& params) {
    auto variant = trim(params[0].getValue());
    if (variant == "bm25") {
        _variant = Variant::BM25;
    } else if (variant == "item") {
        _variant = Variant::ITEM;
    } else {
        return fail("The first parameter must be 'bm25' or 'item', but was '%s'", params[0].getValue().c_str());
    }
    std::optional<std::string>                              field_name;
    std::optional<std::string>                              label_dim;
    std::array<std::optional<std::string>, max_label_parts> label_part_dims;
    std::array<std::optional<std::string>, elem_slot + 1>   slot_dims; // label parts, field, elem
    std::string                                             cell_type_name = "float";
    std::set<std::string, std::less<>>                      seen;
    for (size_t i = 1; i < params.size(); ++i) {
        const auto& param = params[i].getValue();
        auto        colon = param.find(':');
        if (colon == std::string::npos) {
            return fail("Parameter '%s' must be of the form name:value", param.c_str());
        }
        std::string name(trim(std::string_view(param).substr(0, colon)));
        std::string value(trim(std::string_view(param).substr(colon + 1)));
        if (name.empty() || value.empty()) {
            return fail("Parameter '%s' must be of the form name:value", param.c_str());
        }
        if (!seen.insert(name).second) {
            return fail("Parameter '%s' is given more than once", name.c_str());
        }
        if (name == "field") {
            field_name = value;
        } else if (name == "fields") {
            slot_dims[field_slot] = value;
        } else if (name == "elements") {
            slot_dims[elem_slot] = value;
        } else if (name == "label") {
            label_dim = value;
        } else if (name == "celltype") {
            cell_type_name = value;
        } else if (name.size() == 7 && name.starts_with("label.") && name[6] >= '1' &&
                   name[6] < char('1' + max_label_parts))
        {
            label_part_dims[name[6] - '1'] = value;
        } else {
            return fail("Unknown parameter '%s'", name.c_str());
        }
    }
    if (label_dim.has_value()) {
        if (std::any_of(label_part_dims.begin(), label_part_dims.end(), [](const auto& d) { return d.has_value(); }))
        {
            return fail("Parameters 'label' and 'label.N' cannot be combined");
        }
        _num_label_parts = 0;
        slot_dims[0] = label_dim;
    } else {
        _num_label_parts = 0;
        for (size_t n = 0; n < max_label_parts; ++n) {
            if (label_part_dims[n].has_value()) {
                if (_num_label_parts != n) {
                    return fail("Parameter 'label.%zu' requires 'label.%zu'", n + 1, n);
                }
                _num_label_parts = n + 1;
                slot_dims[n] = label_part_dims[n];
            }
        }
        if (_num_label_parts == 0) {
            return fail("One of the parameters 'label' or 'label.1' is required");
        }
    }
    auto cell_type = vespalib::eval::value_type::cell_type_from_name(cell_type_name);
    if (!cell_type.has_value()) {
        return fail("'%s' is not a valid tensor cell type", cell_type_name.c_str());
    }
    if (field_name.has_value() && field_name.value() == wrapper_field_name) {
        if (_variant == Variant::BM25) {
            return fail("The 'bm25' variant has no scores for field '%s' (the labeled() query item wrappers)",
                        field_name.value().c_str());
        }
        _wrappers_only = true;
    } else if (field_name.has_value()) {
        _field = env.getFieldByName(field_name.value());
        if (_field == nullptr && _variant == Variant::ITEM) {
            // A position field is searched through its zcurve attribute. Whether the attribute belongs
            // to a position field is only known from the geo locations of the query.
            _field = env.getFieldByName(PositionDataType::getZCurveFieldName(field_name.value()));
            _position_field = (_field != nullptr);
        }
        if (_field == nullptr) {
            return fail("Unknown field '%s'", field_name.value().c_str());
        }
        if (_variant == Variant::BM25 && _field->type() != FieldType::INDEX) {
            return fail("Field '%s' is not an index field", field_name.value().c_str());
        }
    }
    // Lay out the dimensions sorted by name, as in the tensor type.
    std::vector<std::pair<std::string, size_t>> dims; // name, slot
    for (size_t slot = 0; slot < slot_dims.size(); ++slot) {
        if (slot_dims[slot].has_value()) {
            dims.emplace_back(slot_dims[slot].value(), slot);
        }
    }
    std::sort(dims.begin(), dims.end());
    std::vector<ValueType::Dimension> type_dims;
    _label_pos.assign(std::max(_num_label_parts, size_t(1)), 0);
    for (size_t pos = 0; pos < dims.size(); ++pos) {
        const auto& [dim_name, slot] = dims[pos];
        if (pos > 0 && dims[pos - 1].first == dim_name) {
            return fail("Dimension name '%s' is used more than once", dim_name.c_str());
        }
        if (slot == field_slot) {
            _field_pos = pos;
        } else if (slot == elem_slot) {
            _elem_pos = pos;
        } else {
            _label_pos[slot] = pos;
        }
        type_dims.emplace_back(dim_name);
    }
    _num_dims = dims.size();
    _value_type = ValueType::make_type(cell_type.value(), std::move(type_dims));
    if (_value_type.is_error()) {
        return fail("Invalid tensor dimension name(s) for the output tensor");
    }
    if (_variant == Variant::BM25 && !setup_bm25_fields(env)) {
        return false;
    }
    _empty_output = FastValueBuilderFactory::get().make_empty(_value_type);
    describeOutput("out",
                   _variant == Variant::BM25 ? "The bm25 score for the terms carrying query item labels"
                                             : "The raw score of matching items carrying query item labels (such "
                                               "as nearestNeighbor and labeled query item wrappers), or 1 for "
                                               "matching terms without a raw score",
                   FeatureType::object(_value_type));
    return true;
}

bool LabeledBlueprint::setup_bm25_fields(const fef::IIndexEnvironment& env) {
    const auto& avg_length_param =
        _elem_pos.has_value() ? Bm25Utils::average_element_length() : Bm25Utils::average_field_length();
    _bm25_field_by_id.assign(env.getNumFields(), no_bm25_field);
    for (uint32_t id = 0; id < env.getNumFields(); ++id) {
        const FieldInfo* info = env.getField(id);
        if (info == nullptr || info->type() != FieldType::INDEX) {
            continue;
        }
        if (_field != nullptr && _field->id() != id) {
            continue;
        }
        Bm25Field field{id, info->name(), Bm25Utils::default_k1, Bm25Utils::default_b, std::nullopt};
        // The tuning properties and the shared average lengths are the ones of bm25(<field>).
        Bm25Utils bm25_utils(Bm25Utils::feature_base_name() + "(" + field.name + ").", env.getProperties());
        if (bm25_utils.lookup_param(Bm25Utils::k1(), field.k1) == Trinary::Undefined ||
            bm25_utils.lookup_param(Bm25Utils::b(), field.b) == Trinary::Undefined ||
            bm25_utils.lookup_param(avg_length_param, field.avg_length) == Trinary::Undefined)
        {
            return fail("%s", bm25_utils.last_error().c_str());
        }
        _bm25_field_by_id[id] = _bm25_fields.size();
        _bm25_fields.push_back(std::move(field));
    }
    return true;
}

uint32_t LabeledBlueprint::bm25_field_index(uint32_t field_id) const noexcept {
    return (field_id < _bm25_field_by_id.size()) ? _bm25_field_by_id[field_id] : no_bm25_field;
}

double LabeledBlueprint::avg_length(const fef::IQueryEnvironment& env, const Bm25Field& field) const {
    return _elem_pos.has_value() ? Bm25Utils::lookup_average_element_length(env, field.name, field.avg_length)
                                 : Bm25Utils::lookup_average_field_length(env, field.name, field.avg_length);
}

void LabeledBlueprint::prepareSharedState(const fef::IQueryEnvironment& env, fef::IObjectStore& store) const {
    if (_bm25_fields.empty()) {
        return;
    }
    // Only fields searched by the query can get a score. All query terms are considered here, not just the
    // labeled ones: that is cheaper than resolving the labels, and gives at most a few extra fields.
    std::vector<bool> seen(_bm25_fields.size(), false);
    for (uint32_t i = 0, m = env.getNumTerms(); i < m; ++i) {
        for (ITermFieldRangeAdapter fields(*env.getTerm(i)); fields.valid(); fields.next()) {
            uint32_t idx = bm25_field_index(fields.get().getFieldId());
            if (idx == no_bm25_field || seen[idx]) {
                continue;
            }
            seen[idx] = true;
            const auto& field = _bm25_fields[idx];
            if (_elem_pos.has_value()) {
                Bm25Utils::share_average_element_length(env, store, field.name, field.avg_length);
            } else {
                Bm25Utils::share_average_field_length(env, store, field.name, field.avg_length);
            }
        }
    }
}

FeatureExecutor& LabeledBlueprint::createExecutor(const fef::IQueryEnvironment& env, vespalib::Stash& stash) const {
    auto labeled_terms = util::getTermsByAllLabels(env);
    if (labeled_terms.empty()) {
        return stash.create<ConstantTensorRefExecutor>(*_empty_output);
    }
    const auto& index_env = env.getIndexEnvironment();
    auto        geo_fields = geo_location_fields(env);
    if (_position_field && !geo_fields.contains(_field->name())) {
        return stash.create<ConstantTensorRefExecutor>(*_empty_output);
    }
    LabeledExecutor::Setup setup;
    setup.variant = _variant;
    setup.num_dims = _num_dims;
    setup.elem_pos = _elem_pos;

    // The bm25 params (with the average length) are only resolved for the fields that labeled terms search.
    constexpr uint32_t    no_scorer = std::numeric_limits<uint32_t>::max();
    std::vector<uint32_t> bm25_scorer_by_field(_bm25_fields.size(), no_scorer); // by index into _bm25_fields
    std::map<std::string, vespalib::string_id, std::less<>> ids;
    auto                                                    resolve = [&](std::string_view str) {
        auto itr = ids.find(str);
        if (itr == ids.end()) {
            itr = ids.emplace(std::string(str), setup.handles.add(str)).first;
        }
        return itr->second;
    };
    // positions are only needed for the element dimension
    auto details = _elem_pos.has_value() ? MatchDataDetails::Normal : MatchDataDetails::Interleaved;
    // A term carrying several labels that give the same address (e.g. "a,x" and "a,y" with only label.1)
    // must only be counted once in that cell.
    std::set<std::pair<LabeledExecutor::Address, fef::TermFieldHandle>> added;
    for (const auto& [label, terms] : labeled_terms) {
        LabeledExecutor::Address base{};
        if (_num_label_parts == 0) {
            base[_label_pos[0]] = resolve(label);
        } else {
            auto parts = split_label(label);
            if (parts.size() < _num_label_parts) {
                continue;
            }
            for (size_t i = 0; i < _num_label_parts; ++i) {
                base[_label_pos[i]] = resolve(parts[i]);
            }
        }
        for (const ITermData* term : terms) {
            for (ITermFieldRangeAdapter fields(*term); fields.valid(); fields.next()) {
                const ITermFieldData& tfd = fields.get();
                uint32_t              field_id = tfd.getFieldId();
                bool                  wrapper = (field_id == FieldInfo::no_field().id());
                if ((_field != nullptr && field_id != _field->id()) || (_wrappers_only && !wrapper)) {
                    continue;
                }
                uint32_t bm25_idx = no_bm25_field;
                if (_variant == Variant::BM25) {
                    bm25_idx = bm25_field_index(field_id);
                    if (bm25_idx == no_bm25_field) {
                        continue;
                    }
                }
                auto handle = tfd.getHandle(details);
                if (handle == IllegalHandle) {
                    continue;
                }
                uint32_t scorer_idx = 0;
                double   idf = 0.0;
                double   k1 = 0.0;
                if (_variant == Variant::BM25) {
                    const auto& field = _bm25_fields[bm25_idx];
                    if (bm25_scorer_by_field[bm25_idx] == no_scorer) {
                        bm25_scorer_by_field[bm25_idx] = setup.bm25_scorers.size();
                        setup.bm25_scorers.emplace_back(avg_length(env, field), field.k1, field.b);
                    }
                    scorer_idx = bm25_scorer_by_field[bm25_idx];
                    idf = Bm25Utils::get_inverse_document_frequency(tfd, env, *term);
                    k1 = field.k1;
                }
                const FieldInfo*         info = wrapper ? nullptr : index_env.getField(field_id);
                LabeledExecutor::Address address = base;
                if (_field_pos.has_value()) {
                    if (wrapper) {
                        address[_field_pos.value()] = resolve(wrapper_field_name);
                    } else {
                        address[_field_pos.value()] =
                            resolve(info != nullptr ? field_label(*info, geo_fields) : std::string_view());
                    }
                }
                if (!added.emplace(address, handle).second) {
                    continue;
                }
                // The match data of a term searching a multi-value attribute has no element ids (its single
                // position is always in element 0), so with an element dimension its plain matches are skipped.
                bool no_element_ids = _elem_pos.has_value() && info != nullptr &&
                                      info->type() == FieldType::ATTRIBUTE &&
                                      info->collection() != FieldInfo::CollectionType::SINGLE;
                setup.entries.push_back({address, Bm25Utils::QueryTerm(handle, idf, k1), scorer_idx, no_element_ids});
            }
        }
    }
    if (setup.entries.empty()) {
        return stash.create<ConstantTensorRefExecutor>(*_empty_output);
    }
    return stash.create<LabeledExecutor>(std::move(setup), *_empty_output);
}

} // namespace search::features
