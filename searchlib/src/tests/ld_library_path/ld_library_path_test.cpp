// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <cstdlib>

#include <vespa/log/logf.h>
LOG_SETUP("");

int main(int, char**) {
    LOGF(info, "LD_LIBRARY_PATH='{:s}'", getenv("LD_LIBRARY_PATH"));
    return 0;
}
