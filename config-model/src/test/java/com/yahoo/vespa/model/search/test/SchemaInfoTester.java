// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.search.test;

import com.yahoo.config.model.deploy.TestProperties;
import com.yahoo.schema.ApplicationBuilder;
import com.yahoo.schema.RankProfileRegistry;
import com.yahoo.schema.Schema;
import com.yahoo.schema.derived.SchemaInfo;
import com.yahoo.schema.derived.Summaries;
import com.yahoo.schema.document.SDDocumentType;
import com.yahoo.schema.parser.ParseException;
import com.yahoo.search.config.SchemaInfoConfig;
import com.yahoo.vespa.documentmodel.DocumentSummary;
import com.yahoo.vespa.model.test.utils.DeployLoggerStub;

/**
 * @author bratseth
 */
public class SchemaInfoTester {

    public Schema createSchema(String name) {
        var schema = new Schema(name, null);
        var document = new SDDocumentType(name);
        schema.addDocument(document);
        schema.addSummary(new DocumentSummary("default", schema));
        return schema;
    }

    public String schemaInfoConfig(Schema schema) {
        var schemaInfo = new SchemaInfo(schema, SchemaInfo.IndexMode.INDEX, new RankProfileRegistry(), new Summaries(schema, new DeployLoggerStub(), new TestProperties()));
        var schemaInfoConfigBuilder = new SchemaInfoConfig.Builder();
        schemaInfo.getConfig(schemaInfoConfigBuilder);
        var schemaInfoConfig = schemaInfoConfigBuilder.build();
        return schemaInfoConfig.toString();
    }

    /** Returns the schema info config of the single schema given as text */
    public SchemaInfoConfig.Schema schemaInfoConfigFor(String schemaText) throws ParseException {
        var registry = new RankProfileRegistry();
        var builder = new ApplicationBuilder(registry);
        builder.addSchema(schemaText);
        builder.build(true);
        var schema = builder.getSchema();
        var schemaInfo = new SchemaInfo(schema, "index", registry, new Summaries(schema, new DeployLoggerStub(), new TestProperties()));
        var configBuilder = new SchemaInfoConfig.Builder();
        schemaInfo.getConfig(configBuilder);
        return configBuilder.build().schema(0);
    }

}
