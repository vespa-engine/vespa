// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include "attribute_initializer.h"

#include "attribute_directory.h"
#include "attribute_load_memory_calculator.h"
#include "attributedisklayout.h"
#include "i_attribute_factory.h"

#include <vespa/check_require.h>
#include <vespa/fastos/file_interface.h>
#include <vespa/searchcommon/attribute/attribute_initialization_status.h>
#include <vespa/searchcommon/attribute/config.h>
#include <vespa/searchcommon/attribute/persistent_predicate_params.h>
#include <vespa/searchcore/proton/common/eventlogger.h>
#include <vespa/searchcore/proton/common/memory_usage_logger.h>
#include <vespa/searchcore/proton/initializer/load_memory_usage.h>
#include <vespa/searchlib/attribute/attribute_header.h>
#include <vespa/searchlib/attribute/attributevector.h>
#include <vespa/searchlib/util/fileutil.h>
#include <vespa/vespalib/data/fileheader.h>
#include <vespa/vespalib/stllike/asciistream.h>

#include <cinttypes>

#include <vespa/log/log.h>
LOG_SETUP(".proton.attribute.attribute_initializer");

using proton::initializer::LoadMemoryUsage;
using search::AttributeVector;
using search::CommitParam;
using search::IndexMetaInfo;
using search::attribute::BasicType;
using search::attribute::CollectionType;
using search::attribute::Config;

namespace proton {

using search::attribute::AttributeHeader;

namespace {

std::string extraPredicateType(const search::attribute::PersistentPredicateParams& params) {
    vespalib::asciistream os;
    os << "arity=" << params.arity();
    os << ",lower_bound=" << params.lower_bound();
    os << ",upper_bound=" << params.upper_bound();
    return os.str();
}

std::string extraType(const Config& cfg) {
    if (cfg.basicType().type() == BasicType::Type::TENSOR) {
        return cfg.tensorType().to_spec();
    }
    if (cfg.basicType().type() == BasicType::Type::PREDICATE) {
        return extraPredicateType(cfg.predicateParams());
    }
    return "";
}

std::string extraType(const AttributeHeader& header) {
    if (header.getBasicType().type() == BasicType::Type::TENSOR) {
        return header.getTensorType().to_spec();
    }
    if (header.getBasicType().type() == BasicType::Type::PREDICATE) {
        return extraPredicateType(header.getPredicateParams());
    }
    return "";
}

std::string collectionTypeString(const CollectionType& type, bool detailed) {
    vespalib::asciistream os;
    os << type.asString();
    if (type.type() == CollectionType::Type::WSET && detailed) {
        os << "(";
        bool first = true;
        if (type.createIfNonExistant()) {
            os << "add";
            first = false;
        }
        if (type.removeIfZero()) {
            if (!first) {
                os << ",";
            }
            os << "remove";
        }
        os << ")";
    }
    return os.str();
}

bool headerTypeOK(const AttributeHeader& header, const Config& cfg) {
    if ((header.getBasicType().type() != cfg.basicType().type()) ||
        (header.getCollectionType().type() != cfg.collectionType().type()))
    {
        return false;
    }
    if (header.getCollectionTypeParamsSet() && (header.getCollectionType() != cfg.collectionType())) {
        return false;
    }
    if (cfg.basicType().type() == BasicType::Type::TENSOR) {
        if (header.getTensorType() != cfg.tensorType()) {
            return false;
        }
    }
    if (cfg.basicType().type() == BasicType::PREDICATE) {
        if (header.getPredicateParamsSet()) {
            if (!(header.getPredicateParams() == cfg.predicateParams())) {
                return false;
            }
        }
    }
    return true;
}

AttributeHeader extractHeader(const std::string& attrFileName) {
    auto                 df = search::FileUtil::openFile(attrFileName + ".dat");
    vespalib::FileHeader datHeader;
    datHeader.readFile(*df);
    return AttributeHeader::extractTags(datHeader, attrFileName);
}

void logAttributeTooNew(const AttributeHeader& header, uint64_t serialNum) {
    LOG(info, "Attribute vector '%s' is too new (%" PRIu64 " > %" PRIu64 ")", header.getFileName().c_str(),
        header.getCreateSerialNum(), serialNum);
}

void logAttributeTooOld(const AttributeHeader& header, uint64_t flushedSerialNum, uint64_t serialNum) {
    LOG(info, "Attribute vector '%s' is too old (%" PRIu64 " < %" PRIu64 ")", header.getFileName().c_str(),
        flushedSerialNum, serialNum);
}

void logAttributeWrongType(const AttributeVector::SP& attr, const AttributeHeader& header) {
    const Config& cfg(attr->getConfig());
    std::string   extraCfgType = extraType(cfg);
    std::string   extraHeaderType = extraType(header);
    std::string   cfgCollStr = collectionTypeString(cfg.collectionType(), true);
    std::string headerCollStr = collectionTypeString(header.getCollectionType(), header.getCollectionTypeParamsSet());
    LOG(info, "Attribute vector '%s' is of wrong type (expected %s/%s/%s, got %s/%s/%s)",
        header.getFileName().c_str(), cfg.basicType().asString(), cfgCollStr.c_str(), extraCfgType.c_str(),
        header.getBasicType().asString(), headerCollStr.c_str(), extraHeaderType.c_str());
}

} // namespace

void AttributeInitializer::readHeader() {
    if (!_attrDir->empty()) {
        search::SerialNum serialNum = _attrDir->getFlushedSerialNum();
        std::string       attrFileName = _attrDir->getAttributeFileName(serialNum);
        if (serialNum != 0) {
            _header = std::make_unique<const AttributeHeader>(extractHeader(attrFileName));
            if (_header->getCreateSerialNum() <= _currentSerialNum && headerTypeOK(*_header, _spec.getConfig()) &&
                (serialNum >= _currentSerialNum))
            {
                _header_ok = true;
            }
        }
    }
}

AttributeVector::SP AttributeInitializer::tryLoadAttribute() const {
    search::SerialNum   serialNum = _attrDir->getFlushedSerialNum();
    std::string         attrFileName = _attrDir->getAttributeFileName(serialNum);
    AttributeVector::SP attr = _factory.create(attrFileName, _spec.getConfig());
    attr->set_initialization_status(_initialization_status);
    if (serialNum != 0 && _header) {
        if (!_header_ok) {
            attr->get_initialization_status().start_loading();
            setupEmptyAttribute(attr, serialNum, *_header);
            attr->get_initialization_status().end_loading();
            return attr;
        }
        if (!loadAttribute(attr, serialNum)) {
            return AttributeVector::SP();
        }
    } else {
        attr->get_initialization_status().start_loading();
        _factory.setupEmpty(attr, _currentSerialNum);
        attr->get_initialization_status().end_loading();
    }
    return attr;
}

bool AttributeInitializer::loadAttribute(const AttributeVectorSP& attr, search::SerialNum serialNum) const {
    CHECK(attr->hasLoadData());
    vespalib::Timer timer;
    std::string     document_type_and_subdb_name = _doc_type_and_subdb_name->combined_name();
    EventLogger::loadAttributeStart(document_type_and_subdb_name, attr->getName());
    auto label = document_type_and_subdb_name + "/" + attr->getName();
    MemoryUsageLogger::log("start load attribute", label);
    if (!attr->load(&_shared_executor)) {
        LOG(warning, "Could not load attribute vector '%s' from disk. Returning empty attribute vector",
            attr->getBaseFileName().full_path().c_str());
        return false;
    } else {
        attr->set_reserved_doc_values();
        attr->commit(CommitParam(serialNum, CommitParam::UpdateStats::SKIP));
        EventLogger::loadAttributeComplete(document_type_and_subdb_name, attr->getName(), timer.elapsed());
        MemoryUsageLogger::log("finish load attribute", label);
    }
    return true;
}

void AttributeInitializer::setupEmptyAttribute(AttributeVectorSP& attr, search::SerialNum serialNum,
                                               const AttributeHeader& header) const {
    CHECK(_currentSerialNum.has_value());
    if (header.getCreateSerialNum() > _currentSerialNum.value()) {
        logAttributeTooNew(header, _currentSerialNum.value());
    }
    if (serialNum < _currentSerialNum.value()) {
        logAttributeTooOld(header, serialNum, _currentSerialNum.value());
    }
    if (!headerTypeOK(header, attr->getConfig())) {
        logAttributeWrongType(attr, header);
    }
    LOG(info, "Returning empty attribute vector for '%s'", attr->getBaseFileName().full_path().c_str());
    _factory.setupEmpty(attr, _currentSerialNum);
    attr->commit(CommitParam(serialNum, CommitParam::UpdateStats::SKIP));
}

AttributeVector::SP AttributeInitializer::createAndSetupEmptyAttribute() const {
    AttributeVector::SP attr = _factory.create(_attrDir->getAttrName(), _spec.getConfig());
    attr->set_initialization_status(_initialization_status);
    attr->get_initialization_status().start_loading();
    _factory.setupEmpty(attr, _currentSerialNum);
    attr->get_initialization_status().end_loading();
    return attr;
}

AttributeInitializer::AttributeInitializer(const std::shared_ptr<AttributeDirectory>& attrDir,
                                           std::shared_ptr<const DocTypeAndSubDbName> doc_type_and_subdb_name_in,
                                           AttributeSpec&& spec, std::optional<uint64_t> currentSerialNum,
                                           const IAttributeFactory& factory, vespalib::Executor& shared_executor)
    : _attrDir(attrDir),
      _doc_type_and_subdb_name(std::move(doc_type_and_subdb_name_in)),
      _spec(std::move(spec)),
      _currentSerialNum(currentSerialNum),
      _factory(factory),
      _shared_executor(shared_executor),
      _header(),
      _header_ok(false),
      _initialization_status(std::make_shared<search::attribute::AttributeInitializationStatus>(_spec.getName())) {
    if (_currentSerialNum.has_value()) {
        readHeader();
    }
}

AttributeInitializer::~AttributeInitializer() = default;

AttributeInitializerResult AttributeInitializer::init() const {
    if (!_attrDir->empty()) {
        return AttributeInitializerResult(tryLoadAttribute());
    } else {
        return AttributeInitializerResult(createAndSetupEmptyAttribute());
    }
}

LoadMemoryUsage AttributeInitializer::get_load_memory_usage() const noexcept {
    if (_header_ok) {
        AttributeLoadMemoryCalculator get_load_memory_usage;
        return get_load_memory_usage(*_header, _spec.getConfig());
    }
    return LoadMemoryUsage();
}

} // namespace proton
