// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "skip_min_feature.h"

#include <vespa/vespalib/util/optimized.h>

namespace search::predicate {

namespace {

#ifdef __x86_64__
class SkipMinFeatureSSE2 : public SkipMinFeature {
public:
    SkipMinFeatureSSE2(const uint8_t* min_feature, FeatureCounts feature_counts);

private:
    typedef char v16u8 __attribute__((vector_size(16)));
    uint32_t next() override;
    uint32_t cmp32(size_t j) {
        v16u8 r0 = _kv[j * 2] >= _min_feature[j * 2];
        v16u8 r1 = _kv[j * 2 + 1] >= _min_feature[j * 2 + 1];
        return __builtin_ia32_pmovmskb128(r0) | (__builtin_ia32_pmovmskb128(r1) << 16);
    }
    void advance();
    const v16u8* _min_feature;
    const v16u8* _kv;
    uint32_t     _sz;
    uint32_t     _chunk;
    uint32_t     _last32;
};

SkipMinFeatureSSE2::SkipMinFeatureSSE2(const uint8_t* min_feature, FeatureCounts feature_counts)
    : _min_feature(reinterpret_cast<const v16u8*>(min_feature)),
      _kv(reinterpret_cast<const v16u8*>(feature_counts.data())),
      _sz(feature_counts.size()),
      _chunk(0),
      _last32(0) {
    advance();
    if (_chunk == 1) {
        _last32 &= ~0x1;
    }
}

void SkipMinFeatureSSE2::advance() {
    for (; (_last32 == 0) && (_chunk < (_sz >> 5)); _last32 = cmp32(_chunk++))
        ;
    if (_last32 == 0) {
        const uint8_t* min_feature = reinterpret_cast<const uint8_t*>(_min_feature);
        const uint8_t* kv = reinterpret_cast<const uint8_t*>(_kv);
        for (size_t i(_chunk << 5); i < _sz; i++) {
            if (kv[i] >= min_feature[i]) {
                _last32 |= 1 << (i - (_chunk << 5));
            }
        }
        _chunk++;
    }
}

uint32_t SkipMinFeatureSSE2::next() {
    if (__builtin_expect(_last32 == 0, true)) {
        advance();
    }
    if (_last32) {
        uint32_t n = vespalib::Optimized::lsbIdx(_last32);
        _last32 &= ~(1 << n);
        n += ((_chunk - 1) << 5);
        return n < _sz ? n : -1;
    } else {
        return -1;
    }
}
#else
class SkipMinFeatureGeneric : public SkipMinFeature {
    const uint8_t* _min_feature;
    FeatureCounts  _feature_counts;
    uint32_t       _cur;

public:
    SkipMinFeatureGeneric(const uint8_t* min_feature, FeatureCounts feature_counts);
    uint32_t next() override;
};

SkipMinFeatureGeneric::SkipMinFeatureGeneric(const uint8_t* min_feature, FeatureCounts feature_counts)
    : _min_feature(min_feature), _feature_counts(feature_counts), _cur(0) {
}

uint32_t SkipMinFeatureGeneric::next() {
    while (_cur < _feature_counts.size()) {
        if (_feature_counts[_cur] >= _min_feature[_cur]) {
            return _cur++;
        }
        ++_cur;
    }
    return -1;
}
#endif

} // namespace

SkipMinFeature::UP SkipMinFeature::create(const uint8_t* min_feature, FeatureCounts feature_counts) {
#ifdef __x86_64__
    return std::make_unique<SkipMinFeatureSSE2>(min_feature, feature_counts);
#else
    return std::make_unique<SkipMinFeatureGeneric>(min_feature, feature_counts);
#endif
}

}
