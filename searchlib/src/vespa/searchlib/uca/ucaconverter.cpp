// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "ucaconverter.h"

#include <vespa/searchlib/common/sortspec.h>
#include <vespa/vespalib/text/utf8.h>

#include <unicode/ustring.h>

#include <mutex>
#include <string>

#include <vespa/log/logf.h>
LOG_SETUP(".search.common.sortspec");

namespace search {
namespace uca {

using vespalib::ConstBufferRef;

namespace {
std::mutex _GlobalDirtyICUThreadSafeLock;
}

BlobConverter::UP UcaConverterFactory::create(string_view local, string_view strength) const {
    return std::make_unique<UcaConverter>(local, strength);
}

UcaConverter::UcaConverter(std::string_view locale, std::string_view strength)
    : _buffer(), _u16Buffer(128), _collator() {
    UErrorCode status = U_ZERO_ERROR;
    Collator*  coll = nullptr;
    {
        std::lock_guard<std::mutex> guard(_GlobalDirtyICUThreadSafeLock);
        coll = Collator::createInstance(icu::Locale(std::string(locale).c_str()), status);
    }
    if (U_SUCCESS(status)) {
        _collator.reset(coll);
        switch (common::sortspec::to_uca_strength(strength)) {
        case common::sortspec::UcaStrength::PRIMARY:
            _collator->setStrength(Collator::PRIMARY);
            break;
        case common::sortspec::UcaStrength::SECONDARY:
            _collator->setStrength(Collator::SECONDARY);
            break;
        case common::sortspec::UcaStrength::TERTIARY:
            _collator->setStrength(Collator::TERTIARY);
            break;
        case common::sortspec::UcaStrength::QUATERNARY:
            _collator->setStrength(Collator::QUATERNARY);
            break;
        case common::sortspec::UcaStrength::IDENTICAL:
            _collator->setStrength(Collator::IDENTICAL);
            break;
        }
    } else {
        delete coll;
        throw std::runtime_error(
            "Failed Collator::createInstance(Locale(std::string(locale).c_str()), status) with locale : " +
            std::string(locale));
    }
}

UcaConverter::~UcaConverter() {
}

int UcaConverter::utf8ToUtf16(const ConstBufferRef& src) const {
    UErrorCode status = U_ZERO_ERROR;
    int32_t    u16Wanted(0);
    u_strFromUTF8(&_u16Buffer[0], _u16Buffer.size(), &u16Wanted, static_cast<const char*>(src.data()), -1, &status);
    if (U_SUCCESS(status)) {
    } else if (status == U_INVALID_CHAR_FOUND) {
        LOGF(warning, "ICU was not able to convert the {} alleged utf8 characters'{}' to utf16", src.size(),
             src.c_str());
    } else if (status == U_BUFFER_OVERFLOW_ERROR) {
        // Ignore as this is handled on the outside.
    } else {
        LOGF(warning, "ICU made a undefined complaint({}) about the {} alleged utf8 characters'{}' to utf16",
             static_cast<int>(status), src.size(), src.c_str());
    }
    return u16Wanted;
}

ConstBufferRef UcaConverter::onConvert(const ConstBufferRef& src) const {
    int32_t u16Wanted(utf8ToUtf16(src));
    if (u16Wanted > (int)_u16Buffer.size()) {
        _u16Buffer.resize(u16Wanted);
        u16Wanted = utf8ToUtf16(src);
    }
    int wanted = _collator->getSortKey(&_u16Buffer[0], u16Wanted, _buffer.ptr(), _buffer.siz());
    _buffer.check();
    if (wanted > _buffer.siz()) {
        _buffer.reserve(wanted);
        wanted = _collator->getSortKey(&_u16Buffer[0], u16Wanted, _buffer.ptr(), _buffer.siz());
        _buffer.check();
    }
    return ConstBufferRef(_buffer.ptr(), wanted);
}

} // namespace uca
} // namespace search
