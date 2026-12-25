// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <string>
#include <string_view>

namespace search::attribute {

/**
 * Holds the path of an attribute on disk and its name.
 */
class BaseName {
    std::string _full_path{};
    std::string _attribute_name{};
    size_t      _dir_path_len{};

public:
    BaseName(std::string_view path);
    BaseName(std::string_view dir_path, std::string_view name);
    BaseName& operator=(std::string_view s);
    ~BaseName();

    // only used by tests
    [[nodiscard]] std::string_view getDirName() const noexcept;

    [[nodiscard]] const std::string& getAttributeName() const noexcept { return _attribute_name; }
    [[nodiscard]] const std::string& full_path() const noexcept { return _full_path; }
};

} // namespace search::attribute
