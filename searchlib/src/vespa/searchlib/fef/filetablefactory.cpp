// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "filetablefactory.h"

#include <fstream>

#include <vespa/log/logf.h>
LOG_SETUP(".fef.filetablefactory");

namespace search::fef {

FileTableFactory::FileTableFactory(const std::string& path) : _path(path) {
}

Table::SP FileTableFactory::createTable(const std::string& name) const {
    std::string completeName(_path);
    completeName.append("/");
    completeName.append(name);
    std::ifstream file(completeName.c_str(), std::ifstream::in);
    if (file.is_open()) {
        Table::SP table(new Table());
        for (;;) {
            double val = 0;
            file >> val;
            if (!file.good()) {
                break;
            }
            table->add(val);
        }
        return table;
    }
    LOGF(warning, "Could not open file '{}' for creating table '{}'", completeName, name);
    return Table::SP(nullptr);
}

} // namespace search::fef
