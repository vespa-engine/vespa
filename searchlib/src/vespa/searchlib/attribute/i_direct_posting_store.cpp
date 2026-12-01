// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "i_direct_posting_store.h"

#include <vespa/searchcommon/attribute/iattributevector.h>

#include <charconv>
#include <type_traits>

namespace search {

static_assert(std::is_same_v<IDirectPostingStore::EnumHandle, attribute::IAttributeVector::EnumHandle>);

namespace {
class StringAsKey final : public IDirectPostingStore::LookupKey {
public:
    StringAsKey(std::string_view key) : _key(key) {}
    ~StringAsKey() override;

    std::string_view asString() const override { return _key; }

private:
    std::string _key;
};

StringAsKey::~StringAsKey() = default;

} // namespace

bool IDirectPostingStore::LookupKey::asInteger(int64_t& value) const {
    std::string_view str = asString();
    const char*      end = str.data() + str.size();
    auto             res = std::from_chars(str.data(), end, value);
    return res.ptr == end;
}

IDirectPostingStore::LookupResult
IDirectPostingStore::lookup(std::string_view term, vespalib::datastore::EntryRef dictionary_snapshot) const {
    return lookup(StringAsKey(term), dictionary_snapshot);
}
} // namespace search
