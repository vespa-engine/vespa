// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.ml;

import java.util.OptionalLong;

/**
 * Estimates the inference memory of a GGUF model in llama.cpp.
 *
 * @author glebashnik
 */
final class LlamacppMemoryEstimator {

    private static final long DEFAULT_FILE_SIZE = 300L * 1024 * 1024;

    private LlamacppMemoryEstimator() {}

    /**
     * Returns the estimated inference memory of a GGUF file with the given size in llama.cpp, in bytes.
     * llama.cpp loads the weights of the file into memory, so the estimate is the file size.
     * With layers offloaded to a GPU, part of the weights is in GPU memory instead, so the estimate can be too high on GPU nodes.
     * The estimate leaves out the KV cache.
     * The size of the KV cache depends on the context size and the number of parallel sequences,
     * and on the numbers of layers and heads in the GGUF header, which the config model does not read.
     * A file of unknown size is estimated as a file of 300 MiB.
     */
    static long estimate(OptionalLong fileSize) {
        return fileSize.orElse(DEFAULT_FILE_SIZE);
    }

}
