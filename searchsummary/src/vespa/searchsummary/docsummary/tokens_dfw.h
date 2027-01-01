// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include "docsum_field_writer.h"

#include <vespa/searchlib/util/token_extractor.h>

#include <memory>
#include <span>

namespace search::docsummary {

class SlimeFillerFilter;

/*
 * Class for writing annotated string field values from document as
 * arrays containing the tokens. For a complex field, the string values of the
 * selected struct sub-fields are written as tokens.
 */
class TokensDFW : public DocsumFieldWriter {
private:
    std::string                        _input_field_name;
    linguistics::TokenExtractor        _token_extractor;
    std::unique_ptr<SlimeFillerFilter> _struct_fields_filter;

public:
    /**
     * @param struct_fields the struct sub-fields of the input field to include in the output, relative to
     *                      it, e.g. "value.s2a" for a map of struct; empty means all of them.
     */
    explicit TokensDFW(const std::string& input_field_name, std::span<const std::string> struct_fields = {});
    ~TokensDFW() override;
    bool isGenerated() const override;
    void insert_field(uint32_t docid, const IDocsumStoreDocument* doc, GetDocsumsState& state,
                      search::common::ElementIds selected_elements, vespalib::slime::Inserter& target) const override;
};

} // namespace search::docsummary
