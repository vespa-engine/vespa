// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "filesizecalculator.h"

#include <vespa/vespalib/data/fileheader.h>

#include <vespa/log/logf.h>
LOG_SETUP(".searchlib.util.filesizecalculator");

namespace search {

namespace {

const std::string fileBitSizeTag = "fileBitSize";

bool byteAligned(uint64_t bitSize) {
    return ((bitSize % 8) == 0);
}

} // namespace

bool FileSizeCalculator::extractFileSize(const vespalib::GenericHeader& header, size_t headerLen,
                                         std::string fileName, uint64_t& fileSize) {
    if (!header.hasTag(fileBitSizeTag)) {
        return true;
    }
    uint64_t fileBitSize = header.getTag(fileBitSizeTag).asInteger();
    uint64_t fileByteSize = fileBitSize / 8;
    if (!byteAligned(fileBitSize)) {
        LOGF(error, "Bad header file size tag for {}, fileBitSize={} which is not a multiple of 8", fileName,
             fileBitSize);
        return false;
    }
    if (fileByteSize < headerLen) {
        LOGF(error, "Bad header file size tag for {}, fileBitSize={} but header is {} bits", fileName, fileBitSize,
             headerLen * 8);
        return false;
    }
    if (fileByteSize > fileSize) {
        LOGF(error, "Bad header file size tag for {}, fileBitSize={} but whole file size is {} bits", fileName,
             fileBitSize, fileSize * 8);
        return false;
    }
    fileSize = fileByteSize;
    return true;
}

} // namespace search
