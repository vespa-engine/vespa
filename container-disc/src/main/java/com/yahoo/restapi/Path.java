// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.restapi;

import ai.vespa.http.HttpURL;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * A normalized path which is able to match strings containing bracketed placeholders and return the
 * values given at the placeholders. The path is split on '/', and each part is then URL decoded.
 * 
 * E.g a path /a/1/bar/fuz/baz/%62%2f
 * will match /a/{foo}/bar/{b}/baz/{c}
 * and return foo=1, b=fuz, and c=c/
 * 
 * Only full path elements may be placeholders, i.e /a{bar} is not interpreted as one.
 * 
 * If the path spec ends with /{*}, it will match urls with any rest path.
 * The rest path (not including the trailing slash) will be available as getRest().
 * A spec which is only /{*} is not a prefix: it matches paths with exactly one element, which is then available as get("*").
 * 
 * Note that for convenience in common use this has state which changes as a side effect of each
 * {@link Path#matches(String)} invocation. It is therefore for single thread use.
 *
 * To match many paths against the same spec, parse it once with {@link Spec#of}, and use {@link Path#matches(Spec)}.
 * A Spec never changes, so one instance can be shared by all threads.
 *
 * @author bratseth
 */
public class Path {

    // This path
    private final HttpURL.Path path;
    private List<String> segments; // Use segments() instead

    // Info about the last match
    private final Map<String, String> values = new HashMap<>();
    private HttpURL.Path rest;

    /** Creates a new Path for matching the given URI against patterns, which uses {@link HttpURL#requirePathSegment} as a segment validator. */
    public Path(URI uri) {
        this.path = HttpURL.Path.parse(uri.getRawPath());
    }

    /** Creates a new Path for matching the given URI against patterns, with the given path segment validator. */
    public Path(URI uri, Consumer<String> validator) {
        this.path = HttpURL.Path.parse(uri.getRawPath(), validator);
    }

    /** Create a new Path for matching the given URI against patterns, without any segment validation. */
    public static Path withoutValidation(URI uri) {
        return new Path(uri, __ -> { });
    }

    /**
     * Returns whether this path matches the given spec, such as "/a/{foo}/bar/{*}".
     * This first forgets the values and rest path of the last match, also when it then returns false
     * or throws. Empty path elements never match.
     *
     * @throws IllegalArgumentException if the spec is not a valid path
     */
    public boolean matches(String pathSpec) {
        forgetLastMatch(); // Before parsing, so an invalid spec leaves nothing from the last match behind
        return matches(Spec.of(pathSpec));
    }

    /** As {@link #matches(String)}, with a spec parsed in advance. */
    public boolean matches(Spec spec) {
        forgetLastMatch();
        int size = spec.elements.size();
        if (spec.matchPrefix ? path.length() < size : path.length() != size) return false;

        // Check the literal elements first, so a spec which does not match is rejected without saving any values
        for (int i = 0; i < size; i++)
            if (spec.placeholders[i] == null && ! spec.elements.get(i).equals(segments().get(i))) return false;
        for (int i = 0; i < size; i++)
            if (spec.placeholders[i] != null) values.put(spec.placeholders[i], segments().get(i));

        if (spec.matchPrefix) rest = path.skip(size);
        return true;
    }

    private void forgetLastMatch() {
        values.clear();
        rest = null;
    }

    /** The segments of this path. HttpURL.Path builds a new list on each call, so build it once, when first needed. */
    private List<String> segments() {
        if (segments == null) segments = path.segments();
        return segments;
    }

    /**
     * Returns the value of the given template variable in the last path matched, or null 
     * if the previous matches call returned false or if this has not matched anything yet.
     */
    public String get(String placeholder) {
        return values.get(placeholder);
    }

    /**
     * Returns the rest of the last matched path, or {@code null} if the path spec didn't end with {*},
     * or if the last match failed.
     */
    public HttpURL.Path getRest() {
        return rest;
    }

    /**
     * The path this holds.
     */
    public HttpURL.Path getPath() {
        return path;
    }

    @Override
    public String toString() {
        return path.toString();
    }

    /** A parsed path spec, for matching many paths against without parsing the spec each time. */
    public static final class Spec {

        private final String spec;
        private final List<String> elements; // Without the final {*}, if any
        private final String[] placeholders; // The placeholder name of each element, or null where the element is literal
        private final boolean matchPrefix;

        private Spec(String spec) {
            List<String> elements = HttpURL.Path.parse(spec).segments(); // A new list, which no one else holds
            this.spec = spec;
            this.matchPrefix = elements.size() > 1 && elements.get(elements.size() - 1).equals("{*}");
            this.elements = matchPrefix ? elements.subList(0, elements.size() - 1) : elements;
            this.placeholders = new String[this.elements.size()];
            for (int i = 0; i < placeholders.length; i++) {
                String element = this.elements.get(i);
                if (element.startsWith("{") && element.endsWith("}"))
                    placeholders[i] = element.substring(1, element.length() - 1);
            }
        }

        public static Spec of(String spec) {
            return new Spec(spec);
        }

        /** The spec string this was parsed from. */
        @Override
        public String toString() {
            return spec;
        }

    }

}
