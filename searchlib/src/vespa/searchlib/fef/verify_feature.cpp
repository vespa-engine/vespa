// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "verify_feature.h"

#include "blueprintfactory.h"
#include "blueprintresolver.h"
#include "iindexenvironment.h"

#include <format>

namespace search::fef {

bool verifyFeature(const BlueprintFactory& factory, const IIndexEnvironment& indexEnv, const std::string& featureName,
                   const std::string& desc, std::vector<Message>& errors) {
    indexEnv.hintFeatureMotivation(IIndexEnvironment::VERIFY_SETUP);
    BlueprintResolver resolver(factory, indexEnv);
    resolver.addSeed(featureName);
    bool result = resolver.compile();
    if (!result) {
        const BlueprintResolver::Warnings& warnings(resolver.getWarnings());
        for (const auto& msg : warnings) {
            errors.emplace_back(Level::WARNING, msg);
        }
        std::string msg =
            std::format("verification failed: {} ({})", BlueprintResolver::describe_feature(featureName), desc);
        errors.emplace_back(Level::ERROR, msg);
    }
    return result;
}

} // namespace search::fef
