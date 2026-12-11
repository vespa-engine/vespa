// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * @author glebashnik
 */
class MlModelFileTest {

    @Test
    void redacted_id_leaves_out_the_user_info_query_and_fragment_of_the_url() {
        var file = new MlModelFile(Optional.of(URI.create("https://user:password@example.invalid:8080/model.gguf?token=secret#part")), Optional.empty());

        assertEquals("https://user:password@example.invalid:8080/model.gguf?token=secret#part", file.id());
        assertEquals("https://example.invalid:8080/model.gguf", file.redactedId());
    }

    @Test
    void redacted_id_of_a_url_without_a_scheme_is_its_path() {
        var file = new MlModelFile(Optional.of(URI.create("models/model.gguf?token=secret")), Optional.empty());

        assertEquals("models/model.gguf", file.redactedId());
    }

    @Test
    void redacted_id_of_an_opaque_url_leaves_out_its_query() {
        var file = new MlModelFile(Optional.of(URI.create("s3:bucket/model.gguf?token=secret")), Optional.empty());

        assertEquals("s3:bucket/model.gguf", file.redactedId());
    }

}
