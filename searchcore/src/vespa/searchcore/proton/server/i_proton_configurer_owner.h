// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#pragma once

#include <vespa/document/bucket/bucketspace.h>
#include <vespa/searchcore/proton/common/doctypename.h>
#include <vespa/searchcore/proton/server/bootstrapconfig.h>
#include <vespa/searchcore/proton/server/documentdbconfig.h>
#include <vespa/vespalib/util/threadstackexecutor.h>

#include <memory>
#include <string>
#include <vector>

namespace proton {

class DocumentDBConfigOwner;

/*
 * Interface class for owner of a proton configurer, with callback methods
 * for adding/removing document dbs and applying bootstrap config.
 */
class IProtonConfigurerOwner {
public:
    using InitializeThreads = std::shared_ptr<vespalib::ThreadExecutor>;
    virtual ~IProtonConfigurerOwner() = default;
    virtual std::shared_ptr<DocumentDBConfigOwner>
    addDocumentDB(const DocTypeName& docTypeName, document::BucketSpace bucketSpace, const std::string& configId,
                  const std::shared_ptr<BootstrapConfig>&  bootstrapConfig,
                  const std::shared_ptr<DocumentDBConfig>& documentDBConfig, InitializeThreads initializeThreads) = 0;
    virtual void remove_document_dbs(const std::vector<DocTypeName>& doc_type_names) = 0;
    virtual void applyConfig(const std::shared_ptr<BootstrapConfig>& bootstrapConfig) = 0;
};

} // namespace proton
