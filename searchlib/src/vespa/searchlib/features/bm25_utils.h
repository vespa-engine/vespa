// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <vespa/searchlib/fef/handle.h>
#include <vespa/searchlib/fef/match_data_details.h>
#include <vespa/searchlib/fef/termfieldmatchdata.h>
#include <vespa/vespalib/util/trinary.h>

#include <cstdint>
#include <optional>
#include <string>
#include <vector>

namespace search::fef {

struct DocumentFrequency;
class IObjectStore;
class IQueryEnvironment;
class ITermData;
class ITermFieldData;
class Properties;

} // namespace search::fef

namespace search::features {

/*
 * Class containing shared code between bm25 ranking feature and elementwise bm25 ranking feature.
 */
class Bm25Utils {
    std::string              _property_key_prefix;
    const fef::Properties&   _properties;
    static const std::string _feature_base_name;
    static const std::string _average_element_length;
    static const std::string _average_field_length;
    static const std::string _b;
    static const std::string _k1;
    mutable std::string      _error_message;

    // Object store keys for the average lengths of a field, shared by all bm25 based features of a query.
    static std::string average_field_length_key(const std::string& field_name);
    static std::string average_element_length_key(const std::string& field_name);

public:
    // The default values of the 'k1' and 'b' tuning parameters.
    static constexpr double default_k1 = 1.2;
    static constexpr double default_b = 0.75;

    struct QueryTerm {
        fef::TermFieldHandle           handle;
        const fef::TermFieldMatchData* tfmd;
        double                         idf_mul_k1_plus_one;
        double                         degraded_score;
        QueryTerm(fef::TermFieldHandle handle_, double inverse_doc_freq, double k1_param) noexcept
            : handle(handle_),
              tfmd(nullptr),
              idf_mul_k1_plus_one(inverse_doc_freq * (k1_param + 1)),
              degraded_score(inverse_doc_freq) {}
    };

    /**
     * Calculates the bm25 score of query terms in a field (or its elements), given the average field (or
     * element) length and the 'k1' and 'b' tuning parameters.
     */
    class TermScorer {
        double _avg_length;
        // The 'k1' param determines term frequency saturation characteristics.
        // The 'b' param adjusts the effects of the field (or element) length of the document matched compared to
        // the average length.
        double _k1_mul_b;
        double _k1_mul_one_minus_b;

    public:
        TermScorer(double avg_length, double k1_param, double b_param) noexcept
            : _avg_length(avg_length), _k1_mul_b(k1_param * b_param), _k1_mul_one_minus_b(k1_param * (1 - b_param)) {}
        // The score of a term with the given number of occurrences in a field (or element) of the given length.
        double score(const QueryTerm& term, uint32_t num_occs, uint32_t length) const noexcept {
            double norm_length = ((double)length) / _avg_length;
            double numerator = num_occs * term.idf_mul_k1_plus_one;
            double denominator = num_occs + (_k1_mul_one_minus_b + _k1_mul_b * norm_length);
            return numerator / denominator;
        }
        // The score of a term in the field of the given document, from the interleaved features (number of
        // occurrences and field length). 0 if the term does not match the document.
        double field_score(const QueryTerm& term, uint32_t doc_id) const noexcept {
            if (!term.tfmd->has_ranking_data(doc_id)) {
                return 0.0;
            }
            auto num_occs = term.tfmd->getNumOccs();
            if (num_occs == 0) {
                // Interleaved features are missing. Assume 1 occurrence and average field length.
                return term.degraded_score;
            }
            return score(term, num_occs, term.tfmd->getFieldLength());
        }
    };

    Bm25Utils(const std::string& property_key_prefix, const fef::Properties& properties);
    ~Bm25Utils();
    vespalib::Trinary lookup_param(const std::string& param, double& result) const;
    vespalib::Trinary lookup_param(const std::string& param, std::optional<double>& result) const;
    const std::string& last_error() const { return _error_message; }
    static double calculate_inverse_document_frequency(search::fef::DocumentFrequency doc_freq) noexcept;
    static double get_inverse_document_frequency(const fef::ITermFieldData&    term_field,
                                                 const fef::IQueryEnvironment& env, const fef::ITermData& term);
    // Add a query term to 'terms' for each field of 'term' that searches the given field.
    static void add_field_terms(std::vector<QueryTerm>& terms, const fef::ITermData& term, uint32_t field_id,
                                fef::MatchDataDetails details, const fef::IQueryEnvironment& env, double k1_param);
    // The base name of the bm25 feature, which owns the tuning properties ("bm25(<field>).k1" etc.)
    static const std::string& feature_base_name() noexcept { return _feature_base_name; }
    /**
     * Store the average field (or element) length of the given field in the object store, unless it is
     * already there, to share it between the bm25 based features of a query. This is the configured
     * value if set, otherwise the average length in the index. To be used when preparing shared state.
     */
    static void share_average_field_length(const fef::IQueryEnvironment& env, fef::IObjectStore& store,
                                           const std::string& field_name, const std::optional<double>& configured);
    static void share_average_element_length(const fef::IQueryEnvironment& env, fef::IObjectStore& store,
                                             const std::string& field_name, const std::optional<double>& configured);
    /**
     * The average field (or element) length of the given field: the value shared in the object store of the
     * query environment if present, otherwise the configured value if set, otherwise the average length in
     * the index.
     */
    static double lookup_average_field_length(const fef::IQueryEnvironment& env, const std::string& field_name,
                                              const std::optional<double>& configured);
    static double lookup_average_element_length(const fef::IQueryEnvironment& env, const std::string& field_name,
                                                const std::optional<double>& configured);
    static const std::string& average_element_length() noexcept { return _average_element_length; }
    static const std::string& average_field_length() noexcept { return _average_field_length; }
    static const std::string& b() noexcept { return _b; }
    static const std::string& k1() noexcept { return _k1; }
};

} // namespace search::features
