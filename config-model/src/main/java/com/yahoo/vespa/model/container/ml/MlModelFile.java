// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.config.application.api.ApplicationFile;

import java.net.URI;
import java.util.Objects;
import java.util.Optional;

/**
 * A file of a machine learning model, at a URL, in the application package, or both.
 * A runtime loads the file from its URL when it has one, also when it has a file in the application package.
 *
 * @author glebashnik
 */
public record MlModelFile(Optional<URI> url, Optional<ApplicationFile> file) {

    public MlModelFile {
        Objects.requireNonNull(url);
        Objects.requireNonNull(file);
        if (url.isEmpty() && file.isEmpty())
            throw new IllegalArgumentException("A machine learning model file needs a URL or a file in the application package");
    }

    public static MlModelFile of(ApplicationFile file) {
        return new MlModelFile(Optional.empty(), Optional.of(file));
    }

    /** Returns the URL of this file, or else its path relative to the application package. */
    public String id() {
        return url.map(URI::toString).orElseGet(() -> file.get().getPath().getRelative());
    }

    /**
     * Returns the id of this file without the user info, query and fragment of its URL.
     * They may hold secrets, such as a password or the signature of a presigned URL.
     */
    public String redactedId() {
        if (url.isEmpty()) return id();

        var uri = url.get();
        var scheme = uri.getScheme() == null ? "" : uri.getScheme() + ":";
        // An opaque URL, such as s3:bucket/key, has no authority and no path, and its query is part of its scheme-specific part.
        if (uri.isOpaque()) return scheme + uri.getRawSchemeSpecificPart().split("\\?", 2)[0];

        var authority = uri.getRawAuthority() == null ? "" : "//" + uri.getRawAuthority().substring(uri.getRawAuthority().lastIndexOf('@') + 1);
        var path = uri.getRawPath() == null ? "" : uri.getRawPath();
        return scheme + authority + path;
    }

}
