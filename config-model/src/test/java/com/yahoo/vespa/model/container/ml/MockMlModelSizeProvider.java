// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.config.application.api.ApplicationFile;
import com.yahoo.config.application.api.ApplicationPackage;
import com.yahoo.config.model.api.MlModelSizeProvider;

import java.net.URI;
import java.util.Objects;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * Gives the sizes of the files in the application package, and the given sizes of the files at URLs.
 *
 * @author glebashnik
 */
public class MockMlModelSizeProvider implements MlModelSizeProvider {

    private final Function<URI, OptionalLong> urlSizes;

    public MockMlModelSizeProvider(Function<URI, OptionalLong> urlSizes) {
        this.urlSizes = Objects.requireNonNull(urlSizes);
    }

    @Override
    public OptionalLong sizeInBytes(ApplicationPackage applicationPackage, ApplicationFile file) {
        return file.exists() ? OptionalLong.of(file.getSize()) : OptionalLong.empty();
    }

    @Override
    public OptionalLong sizeInBytes(ApplicationPackage applicationPackage, URI uri) {
        return urlSizes.apply(uri);
    }

}
