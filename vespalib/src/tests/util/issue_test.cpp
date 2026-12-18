// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/issue.h>

using namespace vespalib;

struct MyHandler : Issue::Handler {
    std::vector<std::string> list;
    void handle(const Issue& issue) override { list.push_back(issue.message()); }
};

struct MyException : std::exception {
    std::string my_what;
    MyException(std::string what_in) : my_what(what_in) {}
    const char* what() const noexcept override { return my_what.c_str(); }
};

std::vector<std::string> make_list(std::vector<std::string> list) {
    return list;
}

TEST(IssueTest, log_issue_not_captured) {
    Issue::report(Issue("this should be logged"));
}

TEST(IssueTest, capture_an_issue) {
    MyHandler my_handler;
    {
        Issue::report(Issue("this should be logged"));
        Issue::Binding my_binding = Issue::listen(my_handler);
        Issue::report(Issue("this should be captured"));
    }
    Issue::report(Issue("this should also be logged"));
    EXPECT_EQ(my_handler.list, make_list({"this should be captured"}));
}

TEST(IssueTest, capture_issues_with_nested_bindings) {
    MyHandler my_handler1;
    MyHandler my_handler2;
    {
        Issue::report(Issue("this should be logged"));
        auto my_binding1 = Issue::listen(my_handler1);
        Issue::report(Issue("issue1"));
        {
            auto my_binding2 = Issue::listen(my_handler2);
            Issue::report(Issue("issue2"));
        }
        Issue::report(Issue("issue3"));
    }
    Issue::report(Issue("this should also be logged"));
    EXPECT_EQ(my_handler1.list, make_list({"issue1", "issue3"}));
    EXPECT_EQ(my_handler2.list, make_list({"issue2"}));
}

TEST(IssueTest, handler_can_be_bound_multiple_times) {
    MyHandler my_handler;
    {
        Issue::report(Issue("this should be logged"));
        auto my_binding1 = Issue::listen(my_handler);
        Issue::report(Issue("issue1"));
        {
            auto my_binding2 = Issue::listen(my_handler);
            Issue::report(Issue("issue2"));
        }
        Issue::report(Issue("issue3"));
    }
    Issue::report(Issue("this should also be logged"));
    EXPECT_EQ(my_handler.list, make_list({"issue1", "issue2", "issue3"}));
}

TEST(IssueTest, alternative_report_functions) {
    MyHandler my_handler;
    auto      capture = Issue::listen(my_handler);
    Issue::report(std::string("str"));
    Issue::report("fmt_{}_{}", "msg", 7);
    Issue::report("brace { here }");
    try {
        throw MyException("exception");
    } catch (const std::exception& e) {
        Issue::report(e);
    }
    EXPECT_EQ(my_handler.list, make_list({"str", "fmt_msg_7", "brace { here }", "exception"}));
}

using issue_detail::used_format_args;
static_assert(used_format_args("no fields") == 0);
static_assert(used_format_args("{{escaped}} 100%") == 0);
static_assert(used_format_args("{} and {}") == 0b11);
static_assert(used_format_args("{:>5} {{x}} {}") == 0b11);
static_assert(used_format_args("{1} {0} {1}") == 0b11);
static_assert(used_format_args("{2}") == 0b100);
static_assert(used_format_args("{:{}}") == 0b11);
static_assert(used_format_args("{0:{2}.{1}}") == 0b111);
static_assert(used_format_args("bad %s") == 0);

TEST(IssueTest, format_report_with_indexed_and_nested_fields) {
    MyHandler my_handler;
    auto      capture = Issue::listen(my_handler);
    Issue::report("{1}-{0}", "a", 2);
    Issue::report("[{:>{}}]", "x", 3);
    Issue::report("100% {}", "done");
    EXPECT_EQ(my_handler.list, make_list({"2-a", "[  x]", "100% done"}));
}

// Not compiled; each of these is a compile-time error now:
//   Issue::report("bad %s", "name");   // extra argument not used
//   Issue::report("{} {}", "name");    // missing argument (std::format)
//   Issue::report("{0} {0}", "a", 1);  // second argument not used
