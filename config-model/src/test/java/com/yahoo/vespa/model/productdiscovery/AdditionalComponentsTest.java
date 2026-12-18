// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.productdiscovery;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

public class AdditionalComponentsTest {

    private static final String EMBEDDER = "<component id='embedder' type='gguf-embedder'><transformer-model url='https://example.invalid/m.gguf'/></component>";

    @Test
    void additional_components_are_component_elements_with_unique_ids() {
        assertRejected("An additional component is not well-formed XML: <component id='a'>", "<component id='a'>");
        assertRejected("An additional component must be a <component> element with an id, but is: <handler id='a'/>", "<handler id='a'/>");
        assertRejected("An additional component must be a <component> element with an id, but is: <component class='a.B'/>", "<component class='a.B'/>");
        assertRejected("More than one additional component has an id with the name 'embedder'", EMBEDDER, EMBEDDER);
        assertRejected("More than one additional component has an id with the name 'a'",
                       "<component id='a' class='a.B'/>", "<component id='a:1' class='a.B'/>");

        String other = "<component id='other' class='a.B'/>";
        assertEquals(List.of(other, EMBEDDER), new AdditionalComponents(List.of(other, EMBEDDER)).components());
    }

    private static void assertRejected(String message, String... components) {
        var e = assertThrows(IllegalArgumentException.class, () -> new AdditionalComponents(List.of(components)));
        assertEquals(message, e.getMessage());
    }

}
