// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "documentsummary.h"

#include <vespa/fastlib/io/bufferedfile.h>
#include <vespa/vespalib/util/error.h>
#include <vespa/vespalib/util/size_literals.h>

#include <vespa/log/logf.h>
LOG_SETUP(".searchlib.docsummary.documentsummary");

using vespalib::getLastErrorString;

namespace search::docsummary {

bool DocumentSummary::readDocIdLimit(const std::string& dir, uint32_t& count) {
    char              numbuf[20];
    Fast_BufferedFile qcntfile(4_Ki);
    unsigned int      qcnt;
    std::string       qcntname;
    const char*       p;

    qcntname = dir + "/docsum.qcnt";

    count = qcnt = 0;
    // XXX no checking for success
    qcntfile.ReadOpen(qcntname.c_str());
    if (!qcntfile.IsOpened() || qcntfile.Eof()) {
        return false;
    }
    p = qcntfile.ReadLine(numbuf, sizeof(numbuf));
    while (*p >= '0' && *p <= '9') {
        qcnt = qcnt * 10 + *p++ - '0';
    }
    count = qcnt;
    return true;
}

bool DocumentSummary::writeDocIdLimit(const std::string& dir, uint32_t count) {
    std::string       qcntname = dir + "/docsum.qcnt";
    Fast_BufferedFile qcntfile(4_Ki);

    qcntfile.WriteOpen(qcntname.c_str());
    if (!qcntfile.IsOpened()) {
        LOGF(error, "Could not open {}: {}", qcntname, getLastErrorString());
        return false;
    }
    qcntfile.addNum(count, 0, ' ');
    qcntfile.WriteByte('\n');
    if (!qcntfile.Sync()) {
        LOGF(error, "Could not sync {}: {}", qcntname, getLastErrorString());
        return false;
    }
    if (!qcntfile.Close()) {
        LOGF(error, "Could not sync {}: {}", qcntname, getLastErrorString());
        return false;
    }
    return true;
}

} // namespace search::docsummary
