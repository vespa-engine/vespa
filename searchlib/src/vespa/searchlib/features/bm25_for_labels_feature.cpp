// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "bm25_for_labels_feature.h"

#include "constant_tensor_executor.h"
#include "utils.h"

#include <vespa/eval/eval/fast_value.h>
#include <vespa/searchlib/fef/feature_type.h>
#include <vespa/searchlib/fef/fieldinfo.h>
#include <vespa/searchlib/fef/iqueryenvironment.h>
#include <vespa/searchlib/fef/itermdata.h>
#include <vespa/searchlib/fef/match_data_details.h>
#include <vespa/searchlib/tensor/fast_value_view.h>
#include <vespa/vespalib/util/shared_string_repo.h>
#include <vespa/vespalib/util/stash.h>

#include <algorithm>

namespace search::features {

using fef::Blueprint;
using fef::FeatureExecutor;
using fef::FeatureType;
using fef::ITermData;
using fef::MatchDataDetails;
using search::tensor::FastValueView;
using vespalib::Trinary;
using vespalib::eval::FastValueBuilderFactory;
using vespalib::eval::TypedCells;
using vespalib::eval::Value;
using vespalib::eval::ValueType;

namespace {

/**
 * Executor calculating the BM25 score in a single index field for the terms carrying each query item
 * label, as a tensor<float>(label{}) with one cell per label that scored for the document.
 */
class Bm25ForLabelsExecutor : public fef::FeatureExecutor {
    using QueryTerm = Bm25Utils::QueryTerm;

    std::vector<std::vector<QueryTerm>> _terms_per_label; // in label order
    Bm25Utils::TermScorer               _scorer;

    vespalib::SharedStringRepo::Handles    _labels;       // every candidate label, resolved once
    vespalib::StringIdVector               _view_labels;  // per document scoring subset, non-owning
    std::vector<float>                     _view_cells;   // per document scores, parallel to _view_labels
    const vespalib::eval::Value&           _empty_output; // owned by the blueprint
    std::unique_ptr<vespalib::eval::Value> _output;

public:
    Bm25ForLabelsExecutor(std::vector<std::pair<std::string, std::vector<QueryTerm>>> labeled_terms,
                          double avg_field_length, double k1_param, double b_param,
                          const vespalib::eval::Value& empty_output);
    ~Bm25ForLabelsExecutor() override;

    void handle_bind_match_data(const fef::MatchData& match_data) override;
    void execute(uint32_t docId) override;
};

std::vector<Bm25Utils::QueryTerm> collect_field_terms(const std::vector<const ITermData*>& terms, uint32_t field_id,
                                                      const fef::IQueryEnvironment& env, double k1_param) {
    std::vector<Bm25Utils::QueryTerm> field_terms;
    for (const ITermData* term : terms) {
        Bm25Utils::add_field_terms(field_terms, *term, field_id, MatchDataDetails::Interleaved, env, k1_param);
    }
    return field_terms;
}

Bm25ForLabelsExecutor::Bm25ForLabelsExecutor(
    std::vector<std::pair<std::string, std::vector<QueryTerm>>> labeled_terms, double avg_field_length,
    double k1_param, double b_param, const Value& empty_output)
    : FeatureExecutor(),
      _terms_per_label(),
      _scorer(avg_field_length, k1_param, b_param),
      _labels(),
      _view_labels(),
      _view_cells(),
      _empty_output(empty_output),
      _output() {
    _terms_per_label.reserve(labeled_terms.size());
    _labels.reserve(labeled_terms.size());
    for (auto& labeled_term : labeled_terms) {
        // Labels are resolved once here, not per document, since every document uses the same labels.
        _labels.add(labeled_term.first);
        _terms_per_label.push_back(std::move(labeled_term.second));
    }
    _view_labels.reserve(labeled_terms.size());
    _view_cells.reserve(labeled_terms.size());
}

Bm25ForLabelsExecutor::~Bm25ForLabelsExecutor() = default;

void Bm25ForLabelsExecutor::handle_bind_match_data(const fef::MatchData& match_data) {
    for (auto& terms : _terms_per_label) {
        for (auto& term : terms) {
            term.tfmd = match_data.resolveTermField(term.handle);
        }
    }
}

void Bm25ForLabelsExecutor::execute(uint32_t doc_id) {
    _view_labels.clear();
    _view_cells.clear();
    const auto& labels = _labels.view();
    for (uint32_t i = 0, m = _terms_per_label.size(); i < m; ++i) {
        double score = 0;
        for (const auto& term : _terms_per_label[i]) {
            score += _scorer.field_score(term, doc_id);
        }
        if (score != 0.0) {
            _view_labels.push_back(labels[i]);
            _view_cells.push_back(score);
        }
    }
    if (_view_cells.empty()) {
        outputs().set_object(0, _empty_output);
        return;
    }
    _output = std::make_unique<FastValueView>(_empty_output.type(), _view_labels, TypedCells(_view_cells), 1,
                                              _view_cells.size());
    outputs().set_object(0, *_output);
}

} // namespace

Bm25ForLabelsBlueprint::Bm25ForLabelsBlueprint()
    : Blueprint("bm25_for_labels"),
      _field(nullptr),
      _k1_param(Bm25Utils::default_k1),
      _b_param(Bm25Utils::default_b),
      _avg_field_length(),
      _value_type(ValueType::from_spec("tensor<float>(label{})")),
      _empty_output() {
}

Bm25ForLabelsBlueprint::~Bm25ForLabelsBlueprint() = default;

void Bm25ForLabelsBlueprint::visitDumpFeatures(const fef::IIndexEnvironment&, fef::IDumpFeatureVisitor&) const {
}

Blueprint::UP Bm25ForLabelsBlueprint::createInstance() const {
    return std::make_unique<Bm25ForLabelsBlueprint>();
}

fef::ParameterDescriptions Bm25ForLabelsBlueprint::getDescriptions() const {
    return fef::ParameterDescriptions().desc().indexField(fef::ParameterCollection::ANY);
}

bool Bm25ForLabelsBlueprint::setup(const fef::IIndexEnvironment& env, const fef::ParameterList& params) {
    _field = params[0].asField();
    // The tuning properties and the shared average field length are the ones of bm25(<field>).
    Bm25Utils bm25_utils(Bm25Utils::feature_base_name() + "(" + _field->name() + ").", env.getProperties());
    if (bm25_utils.lookup_param(Bm25Utils::k1(), _k1_param) == Trinary::Undefined) {
        return fail(bm25_utils.last_error());
    }
    if (bm25_utils.lookup_param(Bm25Utils::b(), _b_param) == Trinary::Undefined) {
        return fail(bm25_utils.last_error());
    }
    if (bm25_utils.lookup_param(Bm25Utils::average_field_length(), _avg_field_length) == Trinary::Undefined) {
        return fail(bm25_utils.last_error());
    }
    _empty_output = FastValueBuilderFactory::get().make_empty(_value_type);
    describeOutput("score",
                   "The bm25 score in the given index field for the terms carrying each query item label, "
                   "as a tensor<float>(label{}) with the labels as cell labels",
                   FeatureType::object(_value_type));
    return true;
}

void Bm25ForLabelsBlueprint::prepareSharedState(const fef::IQueryEnvironment& env, fef::IObjectStore& store) const {
    Bm25Utils::share_average_field_length(env, store, _field->name(), _avg_field_length);
}

FeatureExecutor& Bm25ForLabelsBlueprint::createExecutor(const fef::IQueryEnvironment& env,
                                                        vespalib::Stash&              stash) const {
    double avg_field_length = Bm25Utils::lookup_average_field_length(env, _field->name(), _avg_field_length);

    std::vector<std::pair<std::string, std::vector<Bm25Utils::QueryTerm>>> labeled_terms;
    for (auto& labeled_term : util::getTermsByAllLabels(env)) {
        auto field_terms = collect_field_terms(labeled_term.second, _field->id(), env, _k1_param);
        if (!field_terms.empty()) {
            labeled_terms.emplace_back(labeled_term.first, std::move(field_terms));
        }
    }
    if (labeled_terms.empty()) {
        return stash.create<ConstantTensorRefExecutor>(*_empty_output);
    }
    return stash.create<Bm25ForLabelsExecutor>(std::move(labeled_terms), avg_field_length, _k1_param, _b_param,
                                               *_empty_output);
}

} // namespace search::features
