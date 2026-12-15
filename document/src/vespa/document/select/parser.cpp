// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
#include "parser.h"

#include "parser_limits.h"
#include "scanner.h"

#include <vespa/document/base/exceptions.h>
#include <vespa/document/util/stringutil.h>

#include <format>
#include <sstream>

namespace document::select {

namespace {

void verify_expression_not_too_large(std::string_view expr) {
    if (expr.size() > ParserLimits::MaxSelectionByteSize) {
        throw ParsingFailedException(std::format("expression is too large to be parsed (max {} bytes, got {})",
                                                 ParserLimits::MaxSelectionByteSize, expr.size()));
    }
}

} // namespace

std::unique_ptr<Node> Parser::parse(const std::string& str) const {
    verify_expression_not_too_large(str);
    try {
        std::istringstream ss(str);
        DocSelScanner      scanner(&ss);

        std::unique_ptr<Node> root;
        DocSelParser          parser(scanner, _bucket_id_factory, _doc_type_repo, root);
        if (parser.parse() != 0) {
            throw ParsingFailedException(std::format("Unknown parse failure while parsing selection '{}'", str),
                                         VESPA_STRLOC_F);
        }
        return root;
    } catch (const DocSelParser::syntax_error& err) {
        throw ParsingFailedException(
            std::format("{} at column {} when parsing selection '{}'", err.what(), err.location.begin.column, str),
            VESPA_STRLOC_F);
    }
}

} // namespace document::select
