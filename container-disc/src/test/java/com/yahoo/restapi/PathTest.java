// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.restapi;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * @author bratseth
 */
public class PathTest {

    @Test
    void testPath() {
        assertFalse(new Path(URI.create("")).matches("/a/{foo}/bar/{b}"));
        assertFalse(new Path(URI.create("///")).matches("/a/{foo}/bar/{b}"));
        assertFalse(new Path(URI.create("///foo")).matches("/a/{foo}/bar/{b}"));
        assertFalse(new Path(URI.create("///bar/")).matches("/a/{foo}/bar/{b}"));
        Path path = new Path(URI.create("/a/1/bar/fuz"));
        assertTrue(path.matches("/a/{foo}/bar/{b}"));
        assertEquals("1", path.get("foo"));
        assertEquals("fuz", path.get("b"));
    }

    @Test
    void testPathWithRest() {
        {
            Path path = new Path(URI.create("/a/1/bar/fuz/"));
            assertTrue(path.matches("/a/{foo}/bar/{b}/{*}"));
            assertEquals("1", path.get("foo"));
            assertEquals("fuz", path.get("b"));
            assertEquals(List.of(), path.getRest().segments());
        }

        {
            Path path = new Path(URI.create("/a/1/bar/fuz/kanoo"));
            assertTrue(path.matches("/a/{foo}/bar/{b}/{*}"));
            assertEquals("1", path.get("foo"));
            assertEquals("fuz", path.get("b"));
            assertEquals(List.of("kanoo"), path.getRest().segments());
        }

        {
            Path path = new Path(URI.create("/a/1/bar/fuz/kanoo/trips"));
            assertTrue(path.matches("/a/{foo}/bar/{b}/{*}"));
            assertEquals("1", path.get("foo"));
            assertEquals("fuz", path.get("b"));
            assertEquals(List.of("kanoo", "trips"), path.getRest().segments());
        }

        {
            Path path = new Path(URI.create("/a/1/bar/fuz/kanoo/trips/"));
            assertTrue(path.matches("/a/{foo}/bar/{b}/{*}"));
            assertEquals("1", path.get("foo"));
            assertEquals("fuz", path.get("b"));
            assertEquals(List.of("kanoo", "trips"), path.getRest().segments());
        }
    }

    @Test
    void testUrlEncodedPath() {
        assertTrue(new Path(URI.create("/a/%62/c")).matches("/a/b/c"));
        assertFalse(new Path(URI.create("/a/b%2fc"), __ -> {
        }).matches("/a/b/c"));
        assertEquals("path segments cannot be \"\", \".\", or \"..\", but got: '..'",
                assertThrows(IllegalArgumentException.class,
                        () -> new Path(URI.create("/foo")).matches("/foo/bar/%2e%2e")).getMessage());

        Path path = new Path(URI.create("/%61/%2f/%63"), __ -> {
        });
        assertTrue(path.matches("/a/{slash}/{c}"));
        assertEquals("/", path.get("slash"));
        assertEquals("c", path.get("c"));
    }

    @Test
    void testSpec() {
        // Each spec is parsed once, and reused for every path tried against it
        Map<String, Path.Spec> specs = new HashMap<>();
        BiFunction<String, String, Path> match = (spec, uri) -> {
            Path path = new Path(URI.create(uri));
            return path.matches(specs.computeIfAbsent(spec, Path.Spec::of)) ? path : null;
        };
        assertMatch(match.apply("/a/{foo}/bar/{b}", "/a/1/bar/fuz"), Map.of("foo", "1", "b", "fuz"), null);
        assertNull(match.apply("/a/{foo}/bar/{b}", "/a/1/baz/fuz"));
        assertNull(match.apply("/a/{foo}/bar/{b}", "/a/1/bar"));
        assertMatch(match.apply("/a/{foo}/{*}", "/a/1"), Map.of("foo", "1"), List.of());
        assertMatch(match.apply("/a/{foo}/{*}", "/a/1/x/y/"), Map.of("foo", "1"), List.of("x", "y"));
        assertMatch(match.apply("/a/b/", "/a/b"), Map.of(), null); // A trailing slash does not matter
        assertMatch(match.apply("/a/%62", "/a/b"), Map.of(), null); // The spec is URL decoded
        assertMatch(match.apply("/{x}/{x}", "/a/b"), Map.of("x", "b"), null); // The last of two placeholders with the same name wins
        assertMatch(match.apply("/{*}", "/a"), Map.of("*", "a"), null); // Only /{*} is a placeholder named *, not a prefix
        assertNull(match.apply("/{*}", "/a/b"));
    }

    @Test
    void testMatchForgetsLastMatch() {
        Path path = new Path(URI.create("/a/1/x"));
        assertTrue(path.matches("/a/{foo}/{*}"));
        assertTrue(path.matches("/{x}/{y}/{z}"));
        assertNull(path.get("foo"));
        assertNull(path.getRest());

        assertTrue(path.matches("/a/{foo}/{*}"));
        assertFalse(path.matches("/{bar}/2/x")); // Fails after a placeholder
        assertNull(path.get("foo"));
        assertNull(path.get("bar"));
        assertNull(path.getRest());

        assertTrue(path.matches("/a/{foo}/{*}"));
        assertThrows(IllegalArgumentException.class, () -> path.matches("/a/%2e%2e"));
        assertNull(path.get("foo"));
        assertNull(path.getRest());
    }

    private static void assertMatch(Path path, Map<String, String> values, List<String> rest) {
        assertNotNull(path);
        values.forEach((name, value) -> assertEquals(value, path.get(name), name));
        assertEquals(rest, path.getRest() == null ? null : path.getRest().segments());
    }

    @Test
    void testInvalidPaths() {
        assertInvalid(URI.create("/foo/../bar"));
        assertInvalid(URI.create("/foo/%2e%2e/bar"));
        assertInvalidPathSpec(URI.create("/foo/bar"), "/foo/bar/..");
        assertInvalidPathSpec(URI.create("/foo/bar"), "/foo/../bar");
    }

    private void assertInvalid(URI uri) {
        try {
            new Path(uri);
            fail("Expected exception");
        } catch (IllegalArgumentException ignored) {
        }
    }

    private void assertInvalidPathSpec(URI uri, String pathSpec) {
        try {
            Path path = new Path(uri);
            path.matches(pathSpec);
            fail("Expected exception");
        } catch (IllegalArgumentException ignored) {
        }
    }

}
