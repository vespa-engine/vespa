// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "elementwise_bm25_blueprint.h"

#include "bm25_utils.h"
#include "elementwise_blueprint.h"
#include "elementwise_bm25_executor.h"
#include "elementwise_utils.h"

#include <vespa/eval/eval/fast_value.h>
#include <vespa/vespalib/util/stash.h>

namespace search::features {

using fef::Blueprint;
using fef::FeatureExecutor;
using fef::FeatureType;
using fef::FieldType;
using vespalib::Trinary;
using vespalib::eval::FastValueBuilderFactory;
using vespalib::eval::ValueType;

namespace {

struct LookupHelper {
    const std::string nested_feature_name;
    const std::string elementwise_feature_name;
    const Bm25Utils   basic_bm25_utils;
    const Bm25Utils   bm25_utils;
    LookupHelper(const std::string base_name, const fef::ParameterList& params, const auto& properties)
        : nested_feature_name(ElementwiseUtils::nested_feature_name(base_name, params)),
          elementwise_feature_name(ElementwiseUtils::feature_name(base_name, params)),
          basic_bm25_utils(nested_feature_name + ".", properties),
          bm25_utils(elementwise_feature_name + ".", properties) {}
    bool lookup(const std::string& name, auto& result) const {
        return ((basic_bm25_utils.lookup_param(name, result) != Trinary::Undefined) &&
                (bm25_utils.lookup_param(name, result) != Trinary::Undefined));
    }
    std::string error_message() const { return basic_bm25_utils.last_error() + bm25_utils.last_error(); }
};

} // namespace

ElementwiseBm25Blueprint::ElementwiseBm25Blueprint()
    : fef::Blueprint("elementwiseBm25"),
      _field(nullptr),
      _k1_param(Bm25Utils::default_k1),
      _b_param(Bm25Utils::default_b),
      _avg_element_length(),
      _output_tensor_type(ValueType::error_type()) {
}

ElementwiseBm25Blueprint::~ElementwiseBm25Blueprint() = default;

void ElementwiseBm25Blueprint::visitDumpFeatures(const fef::IIndexEnvironment&, fef::IDumpFeatureVisitor&) const {
}

std::unique_ptr<fef::Blueprint> ElementwiseBm25Blueprint::createInstance() const {
    return std::make_unique<ElementwiseBm25Blueprint>();
}

fef::ParameterDescriptions ElementwiseBm25Blueprint::getDescriptions() const {
    return fef::ParameterDescriptions().desc().indexField(fef::ParameterCollection::ANY).string().string();
}

bool ElementwiseBm25Blueprint::setup(const fef::IIndexEnvironment& env, const fef::ParameterList& params) {
    _field = params[0].asField();
    LookupHelper helper{Bm25Utils::feature_base_name(), params, env.getProperties()};
    if (!helper.lookup(Bm25Utils::k1(), _k1_param)) {
        return fail(helper.error_message());
    }
    if (!helper.lookup(Bm25Utils::b(), _b_param)) {
        return fail(helper.error_message());
    }
    if (!helper.lookup(Bm25Utils::average_element_length(), _avg_element_length)) {
        return fail(helper.error_message());
    }
    auto fail_message =
        ElementwiseUtils::build_output_tensor_type(_output_tensor_type, params[1].getValue(), params[2].getValue());
    if (fail_message.has_value()) {
        return fail("%s", fail_message.value().c_str());
    }
    _empty_output = FastValueBuilderFactory::get().make_empty(_output_tensor_type);
    FeatureType output_type = FeatureType::object(_output_tensor_type);
    describeOutput("score", "The elementwise bm25 score for all terms searching in the given index field",
                   output_type);
    return true;
}

void ElementwiseBm25Blueprint::prepareSharedState(const fef::IQueryEnvironment& env, fef::IObjectStore& store) const {
    Bm25Utils::share_average_element_length(env, store, _field->name(), _avg_element_length);
}

fef::FeatureExecutor& ElementwiseBm25Blueprint::createExecutor(const fef::IQueryEnvironment& env,
                                                               vespalib::Stash&              stash) const {
    double avg_element_length = Bm25Utils::lookup_average_element_length(env, _field->name(), _avg_element_length);
    return stash.create<ElementwiseBm25Executor>(*_field, env, avg_element_length, _k1_param, _b_param,
                                                 *_empty_output);
}

} // namespace search::features
