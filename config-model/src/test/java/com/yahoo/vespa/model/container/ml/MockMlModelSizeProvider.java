// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.config.application.api.ApplicationFile;
import com.yahoo.config.application.api.ApplicationPackage;
import com.yahoo.config.model.api.MlModelSizeProvider;

import java.net.URI;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;

/**
 * Gives the sizes of the files in the application package.
 * For the files at URLs, gives the sizes and contents which the constructor gets.
 *
 * @author glebashnik
 */
public class MockMlModelSizeProvider implements MlModelSizeProvider {

    private final Function<URI, OptionalLong> urlSizes;
    private final Function<URI, Optional<byte[]>> urlContents;

    public MockMlModelSizeProvider(Function<URI, OptionalLong> urlSizes) {
        this(urlSizes, uri -> Optional.empty());
    }

    public MockMlModelSizeProvider(Function<URI, OptionalLong> urlSizes, Function<URI, Optional<byte[]>> urlContents) {
        this.urlSizes = Objects.requireNonNull(urlSizes);
        this.urlContents = Objects.requireNonNull(urlContents);
    }

    @Override
    public OptionalLong sizeInBytes(ApplicationPackage applicationPackage, ApplicationFile file) {
        return file.exists() ? OptionalLong.of(file.getSize()) : OptionalLong.empty();
    }

    @Override
    public OptionalLong sizeInBytes(ApplicationPackage applicationPackage, URI uri) {
        return urlSizes.apply(uri);
    }

    @Override
    public Optional<byte[]> readBytes(ApplicationPackage applicationPackage, URI uri, long offset, int length) {
        return urlContents.apply(uri).map(contents -> Arrays.copyOfRange(contents, (int) Math.min(offset, contents.length),
                                                                         (int) Math.min(offset + length, contents.length)));
    }

}
