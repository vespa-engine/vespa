// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "basename.h"

#include <format>
#include <utility>

namespace search::attribute {

namespace {

std::string join(std::string_view base, std::string_view name) {
    auto sep = base.empty() ? "" : "/";
    return std::format("{}{}{}", base, sep, name);
}

std::pair<std::string_view, std::string_view> split(std::string_view path) {
    auto pos = path.rfind('/');
    if (pos == std::string_view::npos) {
        return {"", path};
    } else {
        return {path.substr(0, pos), path.substr(pos + 1)};
    }
}

} // namespace

BaseName::BaseName(std::string_view base, std::string_view name) : BaseName(join(base, name)) {
}

BaseName::BaseName(std::string_view s) : _full_path(s) {
    const auto [dir, attr] = split(_full_path);
    _dir_path_len = dir.size();
    _attribute_name = attr;
}

BaseName& BaseName::operator=(std::string_view s) {
    BaseName n(s);
    std::swap(*this, n);
    return *this;
}

BaseName::~BaseName() = default;

std::string_view BaseName::getDirName() const noexcept {
    return std::string_view(_full_path).substr(0, _dir_path_len);
}

} // namespace search::attribute
