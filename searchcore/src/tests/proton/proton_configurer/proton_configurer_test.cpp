// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.

#include <vespa/config/subscription/configuri.h>
#include <vespa/document/config/documenttypes_config_fwd.h>
#include <vespa/document/repo/documenttyperepo.h>
#include <vespa/searchcore/proton/common/alloc_config.h>
#include <vespa/searchcore/proton/server/bootstrapconfig.h>
#include <vespa/searchcore/proton/server/document_db_config_owner.h>
#include <vespa/searchcore/proton/server/documentdbconfigmanager.h>
#include <vespa/searchcore/proton/server/i_proton_configurer_owner.h>
#include <vespa/searchcore/proton/server/i_proton_disk_layout.h>
#include <vespa/searchcore/proton/server/proton_config_snapshot.h>
#include <vespa/searchcore/proton/server/proton_configurer.h>
#include <vespa/searchcore/proton/server/threading_service_config.h>
#include <vespa/searchcore/proton/test/bootstrap_config_set_builder.h>
#include <vespa/searchcore/proton/test/document_db_config_set_builder.h>
#include <vespa/vespalib/gtest/gtest.h>
#include <vespa/vespalib/util/threadstackexecutor.h>

#include <map>

using namespace config;
using namespace proton;
using namespace vespa::config::search::core;
using namespace vespa::config::search::summary;
using namespace vespa::config::search;
using namespace cloud::config::filedistribution;
using vespa::config::content::core::BucketspacesConfigBuilder;

using InitializeThreads = std::shared_ptr<vespalib::ThreadStackExecutorBase>;
using config::ConfigUri;
using document::DocumentTypeRepo;
using proton::test::BootstrapConfigSetBuilder;
using proton::test::DocumentDBConfigSetBuilder;
using search::TuneFileDocumentDB;
using search::fef::OnnxModels;
using search::fef::RankingConstants;
using search::fef::RankingExpressions;
using search::index::Schema;
using std::map;
using vespalib::HwInfo;

struct DBConfigFixture : public DocumentDBConfigSetBuilder {
    using UP = std::unique_ptr<DBConfigFixture>;

    DocumentDBConfig::SP getConfig(int64_t generation, std::shared_ptr<DocumenttypesConfig> documentTypes,
                                   const std::string& configId, const std::string& docTypeName) {
        return build(generation, *documentTypes, docTypeName, configId);
    }
};

struct ConfigFixture {
    const std::string                     _configId;
    BootstrapConfigSetBuilder             _bootstrap_config_builder;
    map<std::string, DBConfigFixture::UP> _dbConfig;
    int                                   _idcounter;
    int64_t                               _generation;
    std::shared_ptr<ProtonConfigSnapshot> _cachedConfigSnapshot;

    explicit ConfigFixture(const std::string& id)
        : _configId(id),
          _bootstrap_config_builder(),
          _dbConfig(),
          _idcounter(-1),
          _generation(1),
          _cachedConfigSnapshot() {
        addDocType("_alwaysthere_", "default");
    }

    ~ConfigFixture();

    DBConfigFixture* addDocType(const std::string& name, const std::string& bucket_space) {
        DocumenttypesConfigBuilder::Documenttype dt;
        dt.bodystruct = -1270491200;
        dt.headerstruct = 306916075;
        dt.id = _idcounter--;
        dt.name = name;
        dt.version = 0;
        _bootstrap_config_builder.documenttypes.documenttype.push_back(dt);

        ProtonConfigBuilder::Documentdb db;
        db.inputdoctypename = name;
        db.configid = _configId + "/" + name;
        _bootstrap_config_builder.proton.documentdb.push_back(db);

        BucketspacesConfigBuilder::Documenttype bsdt;
        bsdt.name = name;
        bsdt.bucketspace = bucket_space;
        _bootstrap_config_builder.bucketspaces.documenttype.push_back(bsdt);

        DBConfigFixture::UP fixture = std::make_unique<DBConfigFixture>();
        return _dbConfig.emplace(std::make_pair(name, std::move(fixture))).first->second.get();
    }

    void removeDocType(const std::string& name) {
        auto& documenttypes_builder = _bootstrap_config_builder.documenttypes;
        for (auto it(documenttypes_builder.documenttype.begin()), mt(documenttypes_builder.documenttype.end());
             it != mt; it++)
        {
            if ((*it).name.compare(name) == 0) {
                documenttypes_builder.documenttype.erase(it);
                break;
            }
        }

        auto& proton_builder = _bootstrap_config_builder.proton;
        for (auto it(proton_builder.documentdb.begin()), mt(proton_builder.documentdb.end()); it != mt; it++) {
            if ((*it).inputdoctypename.compare(name) == 0) {
                proton_builder.documentdb.erase(it);
                break;
            }
        }
        _dbConfig.erase(name);
        auto& bucketspaces_builder = _bootstrap_config_builder.bucketspaces;
        for (auto it(bucketspaces_builder.documenttype.begin()), mt(bucketspaces_builder.documenttype.end());
             it != mt; ++it)
        {
            if (it->name == name) {
                bucketspaces_builder.documenttype.erase(it);
                break;
            }
        }
    }

    BootstrapConfig::SP getBootstrapConfig(int64_t generation) const {
        return _bootstrap_config_builder.build(generation, HwInfo());
    }

    std::shared_ptr<ProtonConfigSnapshot> getConfigSnapshot() {
        if (_cachedConfigSnapshot) {
            return _cachedConfigSnapshot;
        }
        int64_t                                     generation = ++_generation;
        auto                                        bootstrap = getBootstrapConfig(generation);
        std::map<DocTypeName, DocumentDBConfig::SP> dbconfigs;
        auto                                        doctypes = bootstrap->getDocumenttypesConfigSP();
        auto                                        repo = bootstrap->getDocumentTypeRepoSP();
        for (auto& db : _dbConfig) {
            DocTypeName name(db.first);
            dbconfigs.insert(std::make_pair(
                name, db.second->getConfig(generation, doctypes, _configId + "/" + db.first, db.first)));
        }
        _cachedConfigSnapshot = std::make_shared<ProtonConfigSnapshot>(bootstrap, dbconfigs);
        return _cachedConfigSnapshot;
    }
    void newConfig() { _cachedConfigSnapshot.reset(); }
};

ConfigFixture::~ConfigFixture() = default;

struct MyProtonConfigurerOwner;

struct MyDocumentDBConfigOwner : public DocumentDBConfigOwner {
    std::string              _name;
    document::BucketSpace    _bucket_space;
    MyProtonConfigurerOwner& _owner;
    MyDocumentDBConfigOwner(const std::string& name, document::BucketSpace bucket_space,
                            MyProtonConfigurerOwner& owner)
        : DocumentDBConfigOwner(), _name(name), _bucket_space(bucket_space), _owner(owner) {}
    ~MyDocumentDBConfigOwner() override;

    void reconfigure(DocumentDBConfig::SP config) override;
    document::BucketSpace getBucketSpace() const override { return _bucket_space; }
};

struct MyLog {
    std::vector<std::string> _log;

    MyLog() : _log() {}
    ~MyLog();

    void appendLog(const std::string& logEntry) { _log.emplace_back(logEntry); }
};

MyLog::~MyLog() = default;

struct MyProtonConfigurerOwner : public IProtonConfigurerOwner, public MyLog {
    vespalib::ThreadStackExecutor                                   _executor;
    std::map<DocTypeName, std::shared_ptr<MyDocumentDBConfigOwner>> _dbs;

    MyProtonConfigurerOwner() : IProtonConfigurerOwner(), MyLog(), _executor(1), _dbs() {}
    ~MyProtonConfigurerOwner() override;

    std::shared_ptr<DocumentDBConfigOwner> addDocumentDB(const DocTypeName&                       docTypeName,
                                                         document::BucketSpace                    bucketSpace,
                                                         const std::string&                       configId,
                                                         const std::shared_ptr<BootstrapConfig>&  bootstrapConfig,
                                                         const std::shared_ptr<DocumentDBConfig>& documentDBConfig,
                                                         InitializeThreads initializeThreads) override {
        (void)bucketSpace;
        (void)configId;
        (void)bootstrapConfig;
        (void)initializeThreads;
        EXPECT_TRUE(_dbs.find(docTypeName) == _dbs.end());
        auto db = std::make_shared<MyDocumentDBConfigOwner>(docTypeName.getName(), bucketSpace, *this);
        _dbs.insert(std::make_pair(docTypeName, db));
        std::ostringstream os;
        os << "add db " << docTypeName.getName() << " " << documentDBConfig->getGeneration();
        _log.emplace_back(os.str());
        return db;
    }
    void remove_document_dbs(const std::vector<DocTypeName>& doc_type_names) override {
        for (const auto& doc_type_name : doc_type_names) {
            ASSERT_FALSE(_dbs.find(doc_type_name) == _dbs.end());
            _dbs.erase(doc_type_name);
            std::ostringstream os;
            os << "remove db " << doc_type_name.getName();
            _log.emplace_back(os.str());
        }
    }
    void applyConfig(const std::shared_ptr<BootstrapConfig>& bootstrapConfig) override {
        std::ostringstream os;
        os << "apply config " << bootstrapConfig->getGeneration();
        _log.emplace_back(os.str());
    }
    void reconfigureDocumentDB(const std::string& name, const DocumentDBConfig& config) {
        std::ostringstream os;
        os << "reconf db " << name << " " << config.getGeneration();
        _log.emplace_back(os.str());
    }
    void sync() { _executor.sync(); }
};

MyProtonConfigurerOwner::~MyProtonConfigurerOwner() = default;
MyDocumentDBConfigOwner::~MyDocumentDBConfigOwner() = default;

void MyDocumentDBConfigOwner::reconfigure(DocumentDBConfig::SP config) {
    _owner.reconfigureDocumentDB(_name, *config);
}

struct MyProtonDiskLayout : public IProtonDiskLayout {
    MyLog& _log;

    explicit MyProtonDiskLayout(MyLog& myLog) : _log(myLog) {}
    void remove(const DocTypeName& docTypeName) override {
        std::ostringstream os;
        os << "remove dbdir " << docTypeName.getName();
        _log.appendLog(os.str());
    }
    void initAndPruneUnused(const std::set<DocTypeName>& docTypeNames) override {
        std::ostringstream os;
        os << "initial dbs ";
        bool first = true;
        for (const auto& docTypeName : docTypeNames) {
            if (!first) {
                os << ",";
            }
            first = false;
            os << docTypeName.getName();
        }
        _log.appendLog(os.str());
    }
};

class ProtonConfigurerTest : public ::testing::Test {
    MyProtonConfigurerOwner            _owner;
    ConfigFixture                      _config;
    std::unique_ptr<IProtonDiskLayout> _diskLayout;
    ProtonConfigurer                   _configurer;

protected:
    ProtonConfigurerTest()
        : _owner(), _config("test"), _diskLayout(), _configurer(_owner._executor, _owner, _diskLayout) {
        _diskLayout = std::make_unique<MyProtonDiskLayout>(_owner);
    }
    ~ProtonConfigurerTest() override;

    void assertLog(const std::vector<std::string>& expLog) { EXPECT_EQ(expLog, _owner._log); }
    void sync() { _owner.sync(); }
    void addDocType(const std::string& name, const std::string& bucket_space = "default") {
        _config.addDocType(name, bucket_space);
    }
    void removeDocType(const std::string& name) { _config.removeDocType(name); }
    void applyConfig() {
        _configurer.reconfigure(_config.getConfigSnapshot());
        sync();
    }

    void applyInitialConfig() {
        applyConfig(); // sets initial pending config
        _configurer.applyInitialConfig(InitializeThreads());
    }
    void reconfigure() {
        _config.newConfig();
        applyConfig();
    }

    void allowReconfig() {
        _configurer.setAllowReconfig(true);
        sync();
    }
    void disableReconfig() { _configurer.setAllowReconfig(false); }
};

ProtonConfigurerTest::~ProtonConfigurerTest() = default;

TEST_F(ProtonConfigurerTest, require_that_nothing_is_applied_before_initial_config) {
    applyConfig();
    assertLog({});
}

TEST_F(ProtonConfigurerTest, require_that_initial_config_is_applied) {
    applyInitialConfig();
    assertLog({"initial dbs _alwaysthere_", "apply config 2", "add db _alwaysthere_ 2"});
}

TEST_F(ProtonConfigurerTest, require_that_new_config_is_blocked) {
    applyInitialConfig();
    reconfigure();
    assertLog({"initial dbs _alwaysthere_", "apply config 2", "add db _alwaysthere_ 2"});
}

TEST_F(ProtonConfigurerTest, require_that_new_config_can_be_unblocked) {
    applyInitialConfig();
    reconfigure();
    allowReconfig();
    assertLog({"initial dbs _alwaysthere_", "apply config 2", "add db _alwaysthere_ 2", "apply config 3",
               "reconf db _alwaysthere_ 3"});
}

TEST_F(ProtonConfigurerTest, require_that_initial_config_is_not_reapplied_due_to_config_unblock) {
    applyInitialConfig();
    allowReconfig();
    assertLog({"initial dbs _alwaysthere_", "apply config 2", "add db _alwaysthere_ 2"});
}

TEST_F(ProtonConfigurerTest, require_that_we_can_add_document_db) {
    applyInitialConfig();
    allowReconfig();
    addDocType("foobar");
    reconfigure();
    assertLog({"initial dbs _alwaysthere_", "apply config 2", "add db _alwaysthere_ 2", "apply config 3",
               "reconf db _alwaysthere_ 3", "add db foobar 3"});
}

TEST_F(ProtonConfigurerTest, require_that_we_can_remove_document_db) {
    addDocType("foobar");
    applyInitialConfig();
    allowReconfig();
    removeDocType("foobar");
    reconfigure();
    assertLog({"initial dbs _alwaysthere_,foobar", "apply config 2", "add db _alwaysthere_ 2", "add db foobar 2",
               "apply config 3", "reconf db _alwaysthere_ 3", "remove db foobar", "remove dbdir foobar"});
}

TEST_F(ProtonConfigurerTest, require_that_document_db_adds_and_reconfigs_are_intermingled) {
    addDocType("foobar");
    applyInitialConfig();
    allowReconfig();
    addDocType("abar");
    removeDocType("foobar");
    addDocType("foobar");
    addDocType("zbar");
    reconfigure();
    assertLog({"initial dbs _alwaysthere_,foobar", "apply config 2", "add db _alwaysthere_ 2", "add db foobar 2",
               "apply config 3", "reconf db _alwaysthere_ 3", "add db abar 3", "reconf db foobar 3",
               "add db zbar 3"});
}

TEST_F(ProtonConfigurerTest, require_that_document_db_removes_are_applied_at_end) {
    addDocType("abar");
    addDocType("foobar");
    addDocType("barbar");
    applyInitialConfig();
    allowReconfig();
    removeDocType("abar");
    removeDocType("barbar");
    reconfigure();
    assertLog({"initial dbs _alwaysthere_,abar,barbar,foobar", "apply config 2", "add db _alwaysthere_ 2",
               "add db abar 2", "add db foobar 2", "add db barbar 2", "apply config 3", "reconf db _alwaysthere_ 3",
               "reconf db foobar 3", "remove db abar", "remove db barbar", "remove dbdir abar",
               "remove dbdir barbar"});
}

TEST_F(ProtonConfigurerTest, require_that_new_configs_can_be_blocked_again) {
    applyInitialConfig();
    reconfigure();
    allowReconfig();
    disableReconfig();
    reconfigure();
    assertLog({"initial dbs _alwaysthere_", "apply config 2", "add db _alwaysthere_ 2", "apply config 3",
               "reconf db _alwaysthere_ 3"});
}

TEST_F(ProtonConfigurerTest, require_that_bucket_space_for_document_type_change_exits) {
    ::testing::FLAGS_gtest_death_test_style = "threadsafe";
    addDocType("globaldoc", "default");
    applyInitialConfig();
    removeDocType("globaldoc");
    addDocType("globaldoc", "global");
    allowReconfig();
    EXPECT_EXIT(reconfigure(), ::testing::ExitedWithCode(1),
                "Bucket space for document type globaldoc changed from default to global");
}

GTEST_MAIN_RUN_ALL_TESTS()
