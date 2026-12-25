// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "bm25_utils.h"

#include "utils.h"

#include <vespa/searchlib/fef/document_frequency.h>
#include <vespa/searchlib/fef/iqueryenvironment.h>
#include <vespa/searchlib/fef/itermdata.h>
#include <vespa/searchlib/fef/itermfielddata.h>
#include <vespa/searchlib/fef/objectstore.h>
#include <vespa/searchlib/fef/properties.h>

#include <algorithm>
#include <cmath>
#include <stdexcept>

#include <vespa/log/log.h>
LOG_SETUP(".features.bm25_utils");

using search::fef::AnyWrapper;
using search::fef::DocumentFrequency;
using search::fef::IObjectStore;
using search::fef::IQueryEnvironment;
using search::fef::ITermData;
using search::fef::ITermFieldData;
using search::fef::MatchDataDetails;
using search::index::FieldLengthInfo;
using vespalib::Trinary;

namespace search::features {

namespace {

// Selects the average field length or the average element length of a field.
using AverageLengthGetter = double (FieldLengthInfo::*)() const noexcept;

double average_length(const IQueryEnvironment& env, const std::string& field_name,
                      const std::optional<double>& configured, AverageLengthGetter getter) {
    if (configured.has_value()) {
        return configured.value();
    }
    return (env.get_field_length_info(field_name).*getter)();
}

void share_average_length(const IQueryEnvironment& env, IObjectStore& store, const std::string& key,
                          const std::string& field_name, const std::optional<double>& configured,
                          AverageLengthGetter getter) {
    if (store.get(key) == nullptr) {
        store.add(key, std::make_unique<AnyWrapper<double>>(average_length(env, field_name, configured, getter)));
    }
}

double lookup_average_length(const IQueryEnvironment& env, const std::string& key, const std::string& field_name,
                             const std::optional<double>& configured, AverageLengthGetter getter) {
    const auto* shared = env.getObjectStore().get(key);
    if (shared != nullptr) {
        return search::fef::objectstore::as_value<double>(*shared);
    }
    return average_length(env, field_name, configured, getter);
}

} // namespace

const std::string Bm25Utils::_feature_base_name("bm25");
const std::string Bm25Utils::_average_element_length("averageElementLength");
const std::string Bm25Utils::_average_field_length("averageFieldLength");
const std::string Bm25Utils::_b("b");
const std::string Bm25Utils::_k1("k1");

Bm25Utils::Bm25Utils(const std::string& property_key_prefix, const fef::Properties& properties)
    : _property_key_prefix(property_key_prefix), _properties(properties) {
}

Bm25Utils::~Bm25Utils() = default;

std::string Bm25Utils::average_field_length_key(const std::string& field_name) {
    return _feature_base_name + ".afl." + field_name;
}

std::string Bm25Utils::average_element_length_key(const std::string& field_name) {
    return _feature_base_name + ".ael." + field_name;
}

void Bm25Utils::share_average_field_length(const IQueryEnvironment& env, IObjectStore& store,
                                           const std::string& field_name, const std::optional<double>& configured) {
    share_average_length(env, store, average_field_length_key(field_name), field_name, configured,
                         &FieldLengthInfo::get_average_field_length);
}

void Bm25Utils::share_average_element_length(const IQueryEnvironment& env, IObjectStore& store,
                                             const std::string& field_name, const std::optional<double>& configured) {
    share_average_length(env, store, average_element_length_key(field_name), field_name, configured,
                         &FieldLengthInfo::get_average_element_length);
}

double Bm25Utils::lookup_average_field_length(const IQueryEnvironment& env, const std::string& field_name,
                                              const std::optional<double>& configured) {
    return lookup_average_length(env, average_field_length_key(field_name), field_name, configured,
                                 &FieldLengthInfo::get_average_field_length);
}

double Bm25Utils::lookup_average_element_length(const IQueryEnvironment& env, const std::string& field_name,
                                                const std::optional<double>& configured) {
    return lookup_average_length(env, average_element_length_key(field_name), field_name, configured,
                                 &FieldLengthInfo::get_average_element_length);
}

Trinary Bm25Utils::lookup_param(const std::string& param, double& result) const {
    std::string key = _property_key_prefix + param;
    auto        value = _properties.lookup(key);
    if (value.found()) {
        try {
            result = std::stod(value.get());
            return Trinary::True;
        } catch (const std::invalid_argument& ex) {
            _error_message =
                std::format("Not able to convert rank property '{}': '{}' to a double value", key, value.get());
            return Trinary::Undefined;
        }
    }
    return Trinary::False;
}

Trinary Bm25Utils::lookup_param(const std::string& param, std::optional<double>& result) const {
    double tmp_result;
    auto   lres = lookup_param(param, tmp_result);
    if (lres == Trinary::True) {
        result = tmp_result;
    }
    return lres;
}

double Bm25Utils::calculate_inverse_document_frequency(DocumentFrequency doc_freq) noexcept {
    double frequency = doc_freq.frequency;
    double count = doc_freq.count;
    count = std::max(1.0, count);
    frequency = std::min(std::max(1.0, frequency), count);
    return std::log(1 + ((count - frequency + 0.5) / (frequency + 0.5)));
}

double Bm25Utils::get_inverse_document_frequency(const ITermFieldData& term_field, const IQueryEnvironment& env,
                                                 const ITermData& term) {
    auto doc_freq = util::lookup_document_frequency(env, term);
    if (doc_freq.has_value()) {
        return calculate_inverse_document_frequency(doc_freq.value());
    }
    double fallback = calculate_inverse_document_frequency(term_field.get_doc_freq());
    return util::lookupSignificance(env, term, fallback);
}

void Bm25Utils::add_field_terms(std::vector<QueryTerm>& terms, const ITermData& term, uint32_t field_id,
                                MatchDataDetails details, const IQueryEnvironment& env, double k1_param) {
    for (size_t i = 0; i < term.numFields(); ++i) {
        const ITermFieldData& term_field = term.field(i);
        if (field_id == term_field.getFieldId()) {
            terms.emplace_back(term_field.getHandle(details), get_inverse_document_frequency(term_field, env, term),
                               k1_param);
        }
    }
}

} // namespace search::features
