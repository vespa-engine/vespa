// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
#include "indexwriteutilities.h"

#include "indexdisklayout.h"
#include "indexreadutilities.h"

#include <vespa/fastlib/io/bufferedfile.h>
#include <vespa/searchlib/common/serialnumfileheadercontext.h>
#include <vespa/searchlib/index/schemautil.h>
#include <vespa/vespalib/io/fileutil.h>
#include <vespa/vespalib/util/exceptions.h>

#include <unistd.h>

#include <filesystem>
#include <sstream>
#include <system_error>

#include <vespa/log/logf.h>
LOG_SETUP(".searchcorespi.index.indexwriteutilities");

using search::FixedSourceSelector;
using search::SerialNum;
using search::TuneFileAttributes;
using search::common::FileHeaderContext;
using search::common::SerialNumFileHeaderContext;
using search::index::Schema;
using search::index::SchemaUtil;
using vespalib::FileHeader;
using vespalib::getErrorString;
using vespalib::getLastErrorString;
using vespalib::IllegalStateException;

namespace fs = std::filesystem;

namespace searchcorespi::index {

namespace {

SerialNum noSerialNumHigh = std::numeric_limits<SerialNum>::max();

}

void IndexWriteUtilities::writeSerialNum(SerialNum serialNum, const std::string& dir,
                                         const FileHeaderContext& fileHeaderContext) {
    const std::string fileName = IndexDiskLayout::getSerialNumFileName(dir);
    const std::string tmpFileName = fileName + ".tmp";

    SerialNumFileHeaderContext snFileHeaderContext(fileHeaderContext, serialNum);
    Fast_BufferedFile          file(16_Ki);
    file.WriteOpen(tmpFileName.c_str());
    FileHeader fileHeader;
    snFileHeaderContext.addTags(fileHeader, fileName);
    fileHeader.putTag(FileHeader::Tag(IndexDiskLayout::SerialNumTag, serialNum));
    bool ok = (fileHeader.writeFile(file) >= fileHeader.getSize());
    if (!ok) {
        LOGF(error, "Unable to write file header '{}'", tmpFileName);
    }
    if (!file.Sync()) {
        ok = false;
        LOGF(error, "Unable to fsync '{}'", tmpFileName);
    }
    if (!file.Close()) {
        ok = false;
        LOGF(error, "Unable to close '{}'", tmpFileName);
    }
    vespalib::File::sync(dir);

    if (ok) {
        std::error_code ec;
        fs::rename(fs::path(tmpFileName), fs::path(fileName), ec);
        ok = !ec;
    }
    if (!ok) {
        std::ostringstream msg;
        msg << "Unable to write serial number to '" << dir << "'.";
        throw IllegalStateException(msg.str());
    }
    vespalib::File::sync(dir);
}

bool IndexWriteUtilities::copySerialNumFile(const std::string& sourceDir, const std::string& destDir) {
    std::string     source = IndexDiskLayout::getSerialNumFileName(sourceDir);
    std::string     dest = IndexDiskLayout::getSerialNumFileName(destDir);
    std::string     tmpDest = dest + ".tmp";
    std::error_code ec;

    fs::copy_file(fs::path(source), fs::path(tmpDest), ec);
    if (ec) {
        LOGF(error, "Unable to copy file '{}'", source);
        return false;
    }
    vespalib::File::sync(tmpDest);
    vespalib::File::sync(destDir);
    fs::rename(fs::path(tmpDest), fs::path(dest), ec);
    if (ec) {
        LOGF(error, "Unable to rename file '{}' to '{}'", tmpDest, dest);
        return false;
    }
    vespalib::File::sync(destDir);
    return true;
}

void IndexWriteUtilities::writeSourceSelector(FixedSourceSelector::SaveInfo& saveInfo, uint32_t sourceId,
                                              const TuneFileAttributes& tuneFileAttributes,
                                              const FileHeaderContext& fileHeaderContext, SerialNum serialNum) {
    SerialNumFileHeaderContext snFileHeaderContext(fileHeaderContext, serialNum);
    if (!saveInfo.save(tuneFileAttributes, snFileHeaderContext)) {
        std::ostringstream msg;
        msg << "Flush of sourceselector failed. Source id = " << sourceId;
        throw IllegalStateException(msg.str());
    }
}

void IndexWriteUtilities::updateDiskIndexSchema(const std::string& indexDir, const Schema& schema,
                                                SerialNum serialNum) {
    std::string schemaName = IndexDiskLayout::getSchemaFileName(indexDir);
    Schema      oldSchema;
    if (!oldSchema.loadFromFile(schemaName)) {
        LOGF(error, "Could not open schema '{}'", schemaName);
        return;
    }
    if (!SchemaUtil::validateSchema(oldSchema)) {
        LOGF(error, "Could not validate schema loaded from '{}'", schemaName);
        return;
    }
    Schema::UP newSchema = Schema::intersect(oldSchema, schema);
    if (*newSchema == oldSchema) {
        return;
    }
    if (serialNum != noSerialNumHigh) {
        SerialNum oldSerial = IndexReadUtilities::readSerialNum(indexDir);
        if (oldSerial >= serialNum) {
            return;
        }
    }
    std::string schemaTmpName = schemaName + ".tmp";
    std::string schemaOrigName = schemaName + ".orig";
    fs::remove(fs::path(schemaTmpName));
    if (!newSchema->saveToFile(schemaTmpName)) {
        LOGF(error, "Could not save schema to '{}'", schemaTmpName);
    }
    std::error_code ec;
    auto            schema_orig_exists = std::filesystem::exists(std::filesystem::path(schemaOrigName), ec);
    if (!schema_orig_exists) {
        if (ec) {
            LOGF(error, "Failed to stat orig schema '{}': {}", schemaOrigName, ec.message());
        }
        int linkres = ::link(schemaName.c_str(), schemaOrigName.c_str());
        if (linkres != 0) {
            LOGF(error, "Could not link '{}' to '{}': {}", schemaOrigName, schemaName, getLastErrorString());
        }
        vespalib::File::sync(indexDir);
    }
    int renameres = ::rename(schemaTmpName.c_str(), schemaName.c_str());
    if (renameres != 0) {
        int         error = errno;
        std::string errString = getErrorString(error);
        LOGF(error, "Could not rename '{}' to '{}': {}", schemaTmpName, schemaName, errString);
    }
    vespalib::File::sync(indexDir);
}

} // namespace searchcorespi::index
