// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "tokens_dfw.h"

#include "i_docsum_store_document.h"
#include "slime_filler_filter.h"
#include "tokens_converter.h"

#include <vespa/searchlib/memoryindex/field_inverter.h>

using search::memoryindex::FieldInverter;

namespace search::docsummary {

TokensDFW::TokensDFW(const std::string& input_field_name, std::span<const std::string> struct_fields)
    : DocsumFieldWriter(),
      _input_field_name(input_field_name),
      _token_extractor(_input_field_name, FieldInverter::max_word_len),
      _struct_fields_filter() {
    if (!struct_fields.empty()) {
        auto filter = std::make_unique<SlimeFillerFilter>();
        for (const auto& struct_field : struct_fields) {
            filter->add(struct_field);
        }
        _struct_fields_filter = std::move(filter);
    }
}

TokensDFW::~TokensDFW() = default;

bool TokensDFW::isGenerated() const {
    return false;
}

void TokensDFW::insert_field(uint32_t, const IDocsumStoreDocument* doc, GetDocsumsState&,
                             search::common::ElementIds selected_elements, vespalib::slime::Inserter& target) const {
    if (doc != nullptr) {
        TokensConverter converter(_token_extractor);
        doc->insert_summary_field(_input_field_name, selected_elements, target, &converter,
                                  _struct_fields_filter.get());
    }
}

} // namespace search::docsummary
