// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import com.yahoo.config.model.api.OnnxMemoryStats;

import java.util.Optional;
import java.util.OptionalLong;

/**
 * The properties of a machine learning model file which {@link MlModelRegistry} gets when a model is registered.
 *
 * @param sizeInBytes the size of the file, or empty if the size is unknown
 * @param identity the file reference of a file in the application package, which is a hash of its name and content, or else the URL.
 *                 The identity of a URL stays the same when the content at the URL changes.
 * @param memoryStats the memory statistics which {@code OnnxModelProbe} measured for an ONNX model file, if it measured them
 * @author glebashnik
 */
public record MlModelFileProperties(OptionalLong sizeInBytes, String identity, Optional<OnnxMemoryStats> memoryStats) {
}
