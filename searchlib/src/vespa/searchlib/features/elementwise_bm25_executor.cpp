// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "elementwise_bm25_executor.h"

#include "bm25_utils.h"

#include <vespa/searchlib/fef/iqueryenvironment.h>
#include <vespa/searchlib/fef/itermdata.h>
#include <vespa/searchlib/fef/match_data_details.h>

namespace search::features {

using fef::MatchDataDetails;
using vespalib::eval::Value;

ElementwiseBm25Executor::ElementwiseBm25Executor(const fef::FieldInfo& field, const fef::IQueryEnvironment& env,
                                                 double avg_element_length, double k1_param, double b_param,
                                                 const Value& empty_output)
    : FeatureExecutor(), _terms(), _scorer(avg_element_length, k1_param, b_param), _scores(), _output(empty_output) {
    for (size_t i = 0; i < env.getNumTerms(); ++i) {
        Bm25Utils::add_field_terms(_terms, *env.getTerm(i), field.id(), MatchDataDetails::Normal, env, k1_param);
    }
}

ElementwiseBm25Executor::~ElementwiseBm25Executor() = default;

void ElementwiseBm25Executor::handle_bind_match_data(const fef::MatchData& match_data) {
    for (auto& term : _terms) {
        term.tfmd = match_data.resolveTermField(term.handle);
    }
}

void ElementwiseBm25Executor::apply_bm25_score(uint32_t num_occs, uint32_t element_id, uint32_t element_length,
                                               const QueryTerm& term) {
    feature_t score = _scorer.score(term, num_occs, element_length);
    auto      ins_res = _scores.insert(std::make_pair(element_id, score));
    if (!ins_res.second) {
        ins_res.first->second += score;
    }
}

void ElementwiseBm25Executor::execute(uint32_t doc_id) {
    _scores.clear();
    uint32_t element_id = 0;
    uint32_t element_length = 0;
    uint32_t num_occs = 0;
    for (const auto& term : _terms) {
        if (term.tfmd->has_ranking_data(doc_id)) {
            num_occs = 0;
            for (auto& pos : *term.tfmd) {
                if (num_occs > 0 && element_id == pos.getElementId()) {
                    ++num_occs;
                } else {
                    if (num_occs > 0) {
                        apply_bm25_score(num_occs, element_id, element_length, term);
                    }
                    num_occs = 1;
                    element_id = pos.getElementId();
                    element_length = pos.getElementLen();
                }
            }
            if (num_occs > 0) {
                apply_bm25_score(num_occs, element_id, element_length, term);
            }
        }
    }
    outputs().set_object(0, _output.build(_scores));
}

} // namespace search::features
