// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "shared_string_repo.h"

#include <vespa/check_require.h>
#include <vespa/vespalib/stllike/hash_fun.h>

#include <charconv>
#include <cstdlib>

#include <vespa/log/log.h>
LOG_SETUP(".vespalib.shared_string_repo");

namespace vespalib {

namespace {

bool resolve_should_reclaim_flag() {
    bool no_reclaim = (getenv("VESPA_SHARED_STRING_REPO_NO_RECLAIM") != nullptr);
    return !no_reclaim;
}

} // namespace

const bool SharedStringRepo::should_reclaim = resolve_should_reclaim_flag();

SharedStringRepo::Stats::Stats() : active_entries(0), total_entries(0), max_part_usage(0), memory_usage() {
}

void SharedStringRepo::Stats::merge(const Stats& s) {
    active_entries += s.active_entries;
    total_entries += s.total_entries;
    max_part_usage = std::max(max_part_usage, s.max_part_usage);
    memory_usage.merge(s.memory_usage);
}

size_t SharedStringRepo::Stats::part_limit() {
    return PART_LIMIT;
}

double SharedStringRepo::Stats::id_space_usage() const {
    return (double(max_part_usage) / double(PART_LIMIT));
}

SharedStringRepo::Partition::~Partition() = default;

SharedStringRepo::Partition::Partition()
    : _lock(), _entries(), _free(Entry::npos), _hash(32, Hash(), Equal(_entries)) {
    make_entries(16);
}

SharedStringRepo::Partition::Entry::Entry(Entry&&) noexcept = default;
SharedStringRepo::Partition::Entry::~Entry() = default;

std::string SharedStringRepo::Partition::Entry::as_string() const {
    CHECK(!is_free());
    return _str;
}
void SharedStringRepo::Partition::Entry::add_ref() {
    CHECK(!is_free());
    ++_ref_cnt;
}
bool SharedStringRepo::Partition::Entry::sub_ref() {
    CHECK(!is_free());
    return (--_ref_cnt == 0);
}

std::optional<uint32_t> SharedStringRepo::Partition::find_locked(const AltKey& alt_key) {
    auto pos = _hash.find(alt_key);
    if (pos == _hash.end()) {
        return std::nullopt;
    }
    if (should_reclaim) {
        _entries[pos->idx].add_ref();
    }
    return pos->idx;
}

uint32_t SharedStringRepo::Partition::resolve(const AltKey& alt_key) {
    std::lock_guard guard(_lock);
    if (auto found = find_locked(alt_key)) {
        return found.value();
    }
    uint32_t idx = make_entry(alt_key);
    _hash.force_insert(Key{idx, alt_key.hash});
    return idx;
}

std::optional<uint32_t> SharedStringRepo::Partition::find(const AltKey& alt_key) {
    std::lock_guard guard(_lock);
    return find_locked(alt_key);
}

std::string SharedStringRepo::Partition::as_string(uint32_t idx) const {
    std::lock_guard guard(_lock);
    return _entries[idx].as_string();
}

void SharedStringRepo::Partition::copy(uint32_t idx) {
    std::lock_guard guard(_lock);
    _entries[idx].add_ref();
}

void SharedStringRepo::Partition::reclaim(uint32_t idx) {
    std::lock_guard guard(_lock);
    Entry&          entry = _entries[idx];
    if (entry.sub_ref()) {
        _hash.erase(Key{idx, entry.hash()});
        entry.fini(_free);
        _free = idx;
    }
}

void SharedStringRepo::Partition::find_leaked_entries(size_t my_idx) const {
    for (size_t i = 0; i < _entries.size(); ++i) {
        if (!_entries[i].is_free()) {
            size_t id = (((i << PART_BITS) | my_idx) + 1);
            LOG(warning, "leaked string id: %zu (part: %zu/%d, string: '%s')\n", id, my_idx, NUM_PARTS,
                std::string(_entries[i].view()).c_str());
        }
    }
}

SharedStringRepo::Stats SharedStringRepo::Partition::stats() const {
    Stats           stats;
    std::lock_guard guard(_lock);
    stats.active_entries = _hash.size();
    stats.total_entries = _entries.size();
    stats.max_part_usage = _hash.size();
    // memory footprint of self is counted by SharedStringRepo::stats()
    stats.memory_usage.incAllocatedBytes(sizeof(Entry) * _entries.capacity());
    stats.memory_usage.incUsedBytes(sizeof(Entry) * _entries.size());
    stats.memory_usage.incAllocatedBytes(_hash.getMemoryConsumption() - sizeof(HashType));
    stats.memory_usage.incUsedBytes(_hash.getMemoryUsed() - sizeof(HashType));
    return stats;
}

void SharedStringRepo::Partition::make_entries(size_t hint) {
    hint = std::max(hint, _entries.size() + 1);
    size_t want_mem = roundUp2inN(hint * sizeof(Entry));
    size_t want_entries = want_mem / sizeof(Entry);
    want_entries = std::min(want_entries, PART_LIMIT);
    CHECK(want_entries > _entries.size());
    _entries.reserve(want_entries);
    while (_entries.size() < _entries.capacity()) {
        _entries.emplace_back(_free);
        _free = (_entries.size() - 1);
    }
}

uint32_t SharedStringRepo::Partition::make_entry(const AltKey& alt_key) {
    if (__builtin_expect(_free == Entry::npos, false)) {
        make_entries(_entries.size() * 2);
    }
    uint32_t idx = _free;
    _free = _entries[idx].init(alt_key);
    return idx;
}

SharedStringRepo SharedStringRepo::_repo;

SharedStringRepo::SharedStringRepo() = default;
SharedStringRepo::~SharedStringRepo() {
    if (should_reclaim) {
        for (size_t p = 0; p < _partitions.size(); ++p) {
            _partitions[p].find_leaked_entries(p);
        }
    }
}

SharedStringRepo::Stats SharedStringRepo::stats() {
    Stats stats;
    stats.memory_usage.incAllocatedBytes(sizeof(SharedStringRepo));
    stats.memory_usage.incUsedBytes(sizeof(SharedStringRepo));
    for (const auto& part : _repo._partitions) {
        stats.merge(part.stats());
    }
    return stats;
}

namespace {

uint32_t try_make_direct_id(std::string_view str) noexcept {
    if ((str.size() > SharedStringRepo::FAST_DIGITS) || ((str.size() > 1) && (str[0] == '0'))) {
        return SharedStringRepo::ID_BIAS;
    } else if (str.empty()) {
        return 0;
    } else {
        uint32_t value = 0;
        for (char c : str) {
            if (!std::isdigit(static_cast<unsigned char>(c))) {
                return SharedStringRepo::ID_BIAS;
            } else {
                value = ((value * 10) + (c - '0'));
            }
        }
        return (value + 1);
    }
}

std::string string_from_direct_id(uint32_t id) {
    if (id == 0) {
        return {};
    } else {
        char tmp[16];
        auto res = std::to_chars(tmp, tmp + sizeof(tmp), (id - 1), 10);
        return {tmp, size_t(res.ptr - tmp)};
    }
}

} // namespace

SharedStringRepo::PartKey SharedStringRepo::make_part_key(std::string_view str) noexcept {
    uint64_t full_hash = xxhash::xxh3_64(str.data(), str.size());
    uint32_t part = full_hash & PART_MASK;
    uint32_t local_hash = full_hash >> PART_BITS;
    return {part, AltKey{str, local_hash}};
}

string_id SharedStringRepo::make_id(uint32_t part, uint32_t local_idx) noexcept {
    return string_id(((local_idx << PART_BITS) | part) + ID_BIAS);
}

string_id SharedStringRepo::resolve(std::string_view str) {
    uint32_t direct_id = try_make_direct_id(str);
    if (direct_id < ID_BIAS) {
        return string_id(direct_id);
    }
    auto [part, alt_key] = make_part_key(str);
    return make_id(part, _partitions[part].resolve(alt_key));
}

std::optional<string_id> SharedStringRepo::find(std::string_view str) {
    uint32_t direct_id = try_make_direct_id(str);
    if (direct_id < ID_BIAS) {
        return string_id(direct_id);
    }
    auto [part, alt_key] = make_part_key(str);
    auto local_idx = _partitions[part].find(alt_key);
    if (!local_idx.has_value()) {
        return std::nullopt;
    }
    return make_id(part, local_idx.value());
}

std::string SharedStringRepo::as_string(string_id id) {
    if (id._id >= ID_BIAS) {
        uint32_t part = (id._id - ID_BIAS) & PART_MASK;
        uint32_t local_idx = (id._id - ID_BIAS) >> PART_BITS;
        return _partitions[part].as_string(local_idx);
    } else {
        return string_from_direct_id(id._id);
    }
}

string_id SharedStringRepo::copy(string_id id) {
    if ((id._id >= ID_BIAS) && should_reclaim) {
        uint32_t part = (id._id - ID_BIAS) & PART_MASK;
        uint32_t local_idx = (id._id - ID_BIAS) >> PART_BITS;
        _partitions[part].copy(local_idx);
    }
    return id;
}

void SharedStringRepo::reclaim(string_id id) {
    if ((id._id >= ID_BIAS) && should_reclaim) {
        uint32_t part = (id._id - ID_BIAS) & PART_MASK;
        uint32_t local_idx = (id._id - ID_BIAS) >> PART_BITS;
        _partitions[part].reclaim(local_idx);
    }
}

SharedStringRepo::Handle SharedStringRepo::Handle::handle_from_number_slow(int64_t value) {
    char buf[24];
    auto res = std::to_chars(buf, buf + sizeof(buf), value, 10);
    return Handle(std::string_view(buf, res.ptr - buf));
}

SharedStringRepo::Handles::Handles() : _handles() {
}

SharedStringRepo::Handles::Handles(Handles&& rhs) noexcept : _handles(std::move(rhs._handles)) {
    CHECK(rhs._handles.empty());
}

SharedStringRepo::Handles::~Handles() {
    if (should_reclaim) {
        for (string_id handle : _handles) {
            _repo.reclaim(handle);
        }
    }
}

void SharedStringRepo::Handles::clear() {
    if (should_reclaim) {
        for (string_id handle : _handles) {
            _repo.reclaim(handle);
        }
    }
    _handles.clear();
}

} // namespace vespalib
