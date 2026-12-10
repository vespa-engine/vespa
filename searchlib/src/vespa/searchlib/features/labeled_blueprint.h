// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "labeled_executor.h"

#include <vespa/eval/eval/value.h>
#include <vespa/eval/eval/value_type.h>
#include <vespa/searchlib/fef/blueprint.h>

#include <limits>
#include <memory>
#include <optional>
#include <string>
#include <string_view>
#include <vector>

namespace search::features {

/**
 * Blueprint for the 'labeled' rank feature, giving a sparse tensor with scores for the query terms carrying
 * query item labels. The first parameter is the variant ('bm25' or 'item'); the rest are named parameters
 * of the form name:value:
 *
 *   field:F     only consider field F (default all fields); F = '-' means only the labeled() query item
 *               wrappers (only for the 'item' variant)
 *   fields:D    dimension D gets the field names as labels (otherwise summed over fields); a position
 *               field is named as such, not by its internal zcurve attribute
 *   elements:D  dimension D gets the element ids as labels (otherwise summed over elements)
 *   label:D     dimension D gets the query item labels
 *   label.N:D   (N = 1..4) the query item labels are split on ',' and dimension D gets part N;
 *               (with surrounding whitespace removed); labels with fewer parts than the highest N given
 *               are disregarded
 *   celltype:T  the tensor cell type (default float)
 *
 * Example: labeled(bm25, fields: field, elements: elem, label.1: clause, label.2: variant)
 *
 * The 'bm25' variant gives the bm25 score (with the tuning properties of bm25(<field>)), using element
 * length instead of field length when there is an element dimension. With an element dimension only fields
 * with position data get a score; matches without positions give no cells.
 *
 * The 'item' variant gives the raw score of matching labeled items that set one, like 'itemRawScore': for
 * example the closeness of nearestNeighbor, the dot product of sparseTensorWand, and the score of labeled()
 * query item wrappers. Other matching labeled terms give 1.0, like 'matches'. A raw score has no element,
 * so it is reported in element "0". The wrappers search no field of their own: they have
 * the field name '-' (which cannot be the name of a real field) and element "0", so they are only
 * included with no field or field '-' given.
 *
 * With an element dimension, the elements come from the positions in the match data. A labeled sameElement
 * item gives the elements it matched. The match data of a term searching a multi-value attribute has no
 * element ids, so its plain matches are skipped (giving no cells) rather than reported in a wrong element;
 * a raw score is still reported in element "0". A match without position data in another field is
 * reported in element "0". That is right for single-value fields, but it is also done for multi-value
 * index fields without position data, where the match may be in another element.
 */
class LabeledBlueprint : public fef::Blueprint {
public:
    using Variant = LabeledExecutor::Variant;
    static constexpr size_t   max_label_parts = 4;
    static constexpr uint32_t no_bm25_field = std::numeric_limits<uint32_t>::max();
    // The field name of the labeled() query item wrappers, which search no field of their own
    static constexpr std::string_view wrapper_field_name = "-";

private:
    struct Bm25Field {
        uint32_t              field_id;
        std::string           name;
        double                k1;
        double                b;
        std::optional<double> avg_length; // average element or field length override
    };

    Variant                                _variant;
    const fef::FieldInfo*                  _field;           // nullptr: all fields (or only wrappers)
    bool                                   _wrappers_only;   // field '-' was given
    bool                                   _position_field;  // _field is the zcurve attribute of a position field
    size_t                                 _num_label_parts; // 0: whole label
    std::vector<size_t>                    _label_pos;       // address position per label dimension
    std::optional<size_t>                  _field_pos;
    std::optional<size_t>                  _elem_pos;
    size_t                                 _num_dims;
    std::vector<Bm25Field>                 _bm25_fields;
    std::vector<uint32_t>                  _bm25_field_by_id; // index into _bm25_fields, by field id
    vespalib::eval::ValueType              _value_type;
    std::unique_ptr<vespalib::eval::Value> _empty_output;

    bool setup_bm25_fields(const fef::IIndexEnvironment& env);
    // index into _bm25_fields, or no_bm25_field if the field has no bm25 score
    uint32_t bm25_field_index(uint32_t field_id) const noexcept;
    double avg_length(const fef::IQueryEnvironment& env, const Bm25Field& field) const;

public:
    LabeledBlueprint();
    ~LabeledBlueprint() override;

    void visitDumpFeatures(const fef::IIndexEnvironment& env, fef::IDumpFeatureVisitor& visitor) const override;
    fef::Blueprint::UP createInstance() const override;
    fef::ParameterDescriptions getDescriptions() const override;
    bool setup(const fef::IIndexEnvironment& env, const fef::ParameterList& params) override;
    void prepareSharedState(const fef::IQueryEnvironment& env, fef::IObjectStore& store) const override;
    fef::FeatureExecutor& createExecutor(const fef::IQueryEnvironment& env, vespalib::Stash& stash) const override;
};

} // namespace search::features
