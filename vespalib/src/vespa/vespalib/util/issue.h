// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <concepts>
#include <cstddef>
#include <format>
#include <string>
#include <string_view>
#include <type_traits>

namespace vespalib {

namespace issue_detail {

// Not constexpr: calling it during constant evaluation is a compile
// error whose diagnostic names the problem.
void format_string_does_not_use_all_arguments();

// Returns a bitmask of the argument indexes referenced by the
// replacement fields in 'fmt' (including nested fields in format
// specs, like "{:{}}"). Assumes 'fmt' is already known to be a valid
// std::format string.
consteval unsigned long long used_format_args(std::string_view fmt) {
    unsigned long long used = 0;
    size_t             next_auto = 0;
    auto               field = [&](size_t& i) {
        // 'i' is just past '{'; parse optional arg-id, return just past it
        size_t id = next_auto;
        if (i < fmt.size() && fmt[i] >= '0' && fmt[i] <= '9') {
            id = 0;
            while (i < fmt.size() && fmt[i] >= '0' && fmt[i] <= '9') {
                id = id * 10 + (fmt[i++] - '0');
            }
        } else {
            ++next_auto;
        }
        if (id < 64) {
            used |= (1ull << id);
        }
    };
    for (size_t i = 0; i < fmt.size(); ++i) {
        if (fmt[i] == '{') {
            if (i + 1 < fmt.size() && fmt[i + 1] == '{') {
                ++i;
                continue;
            }
            ++i;
            field(i);
            // scan format spec until closing '}', handling nested fields
            while (i < fmt.size() && fmt[i] != '}') {
                if (fmt[i] == '{') {
                    ++i;
                    field(i);
                    while (i < fmt.size() && fmt[i] != '}') {
                        ++i;
                    }
                }
                ++i;
            }
        } else if (fmt[i] == '}') {
            ++i; // skip escaped "}}"
        }
    }
    return used;
}

/**
 * Wraps std::format_string and additionally requires that every
 * argument is referenced by the format string. std::format silently
 * ignores extra arguments, which would let leftover printf-style
 * calls like report("bad %s", name) compile and drop 'name'.
 **/
template <typename... ArgsT>
struct checked_format_string {
    std::format_string<ArgsT...> fmt;
    template <typename T>
        requires std::convertible_to<const T&, std::string_view>
    consteval checked_format_string(const T& s) : fmt(s) {
        constexpr size_t n = sizeof...(ArgsT);
        static_assert(n <= 64, "too many format arguments");
        unsigned long long want = (n == 64) ? ~0ull : ((1ull << n) - 1);
        if ((used_format_args(fmt.get()) & want) != want) {
            format_string_does_not_use_all_arguments();
        }
    }
};

} // namespace issue_detail

/**
 * An Issue is an error encountered during program execution that will
 * not affect the program flow. It is like an exception that is not
 * (re-)thrown, but rather logged as a warning, or like an error that
 * augments the computation result instead of replacing it. Issues are
 * reported by the code identifying that something is wrong; similar
 * to logging a warning. Issues are handled by an Issue::Handler that
 * is bound to the current thread; similar to try/catch used by
 * exceptions, but rather than disrupting the program flow we only
 * capture any issues encountered along the way. Thread-local data
 * structures are used to match the reporting of an issue with its
 * appropriate handler, making it possible to handle issues across
 * arbitrary synchronous API boundaries without changing the APIs to
 * explicitly wire all issues through them.
 *
 * An Issue object represents a single issue. The static 'report'
 * functions are used to report an issue. The static 'listen' function
 * is used to bind an Issue::Handler to the current thread using a
 * special object that should reside on the stack and unbinds the
 * handler when destructed. Handler bindings can be nested. Issue
 * reports will be routed to the last handler bound to the thread.
 *
 * Note that the objects binding handlers to threads must not be
 * destructed out of order; just let them go out of scope.
 **/
class Issue {
private:
    std::string _message;

public:
    Issue(std::string message);
    const std::string& message() const { return _message; }
    struct Handler {
        virtual void handle(const Issue& issue) = 0;
        virtual ~Handler() = default;
    };
    class Binding {
    public:
        struct Link {
            Handler& handler;
            Link*    next;
        };

    private:
        Link _link;

    public:
        Binding(Handler& handler);
        Binding(Binding&&) = delete;
        Binding(const Binding&) = delete;
        Binding& operator=(Binding&&) = delete;
        Binding& operator=(const Binding&) = delete;
        ~Binding();
    };
    static void report(const Issue& issue);
    static Binding listen(Handler& handler);
    static void report(std::string msg);
    static void report(const std::exception& e);
    template <typename... ArgsT>
    static void report(issue_detail::checked_format_string<std::type_identity_t<ArgsT>...> fmt, ArgsT&&... args) {
        report(std::format(fmt.fmt, std::forward<ArgsT>(args)...));
    }
};

} // namespace vespalib
