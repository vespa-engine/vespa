// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.modelintegration.llamacpp;

import com.yahoo.language.process.Embedder;

import java.time.Instant;
import java.util.Optional;

/**
 * A GGUF embedding model loaded by a {@link LlamacppRuntime}.
 * An empty deadline means the runtime's default timeout; {@link EmbeddedLlamacppRuntime} ignores the deadline.
 *
 * @author ingridhabrekke
 * @author glebashnik
 */
public interface LlamacppEvaluator extends AutoCloseable {

    /**
     * Returns one embedding of a text, an image and a text, which the model reads in that order.
     * The evaluator leaves out an empty text.
     * A runtime must create the evaluator with a multimodal projector,
     * see {@link LlamacppRuntime#evaluatorOf(String, Optional, LlamacppOptions)}.
     *
     * @throws UnsupportedOperationException if this evaluator's runtime does not load a multimodal projector
     */
    default float[] embed(String textBefore, Embedder.Image image, String textAfter, Optional<Instant> deadline) {
        throw new UnsupportedOperationException("This llama.cpp evaluator embeds text only");
    }

    /**
     * Returns the embedding of the text, as the model pools it.
     * llama.cpp normalizes a pooled embedding to unit length (L2 norm).
     *
     * @throws IllegalArgumentException if the text is too long for the model's batch or context size
     */
    float[] embed(String text, Optional<Instant> deadline);

    /**
     * Returns the embedding of each token of the text, in the order of the tokens.
     * The tokens include the special tokens which llama.cpp adds to the text.
     * llama.cpp does not normalize token embeddings.
     * A runtime must create the evaluator with {@link LlamacppOptions.Pooling#NONE}.
     *
     * @throws IllegalArgumentException if the text is too long for the model's batch or context size
     * @throws UnsupportedOperationException if this evaluator's runtime does not return token embeddings
     */
    default float[][] embedTokens(String text, Optional<Instant> deadline) {
        throw new UnsupportedOperationException("This llama.cpp evaluator does not return token embeddings");
    }

    /**
     * Returns the embedding of each token of a text, an image and a text.
     * The model reads them in that order, and an image becomes several tokens.
     * The requirements of {@link #embedTokens(String, Optional)} and
     * {@link #embed(String, Embedder.Image, String, Optional)} apply.
     */
    default float[][] embedTokens(String textBefore, Embedder.Image image, String textAfter, Optional<Instant> deadline) {
        throw new UnsupportedOperationException("This llama.cpp evaluator does not return token embeddings");
    }

    /**
     * Returns the model's chat template applied to an optional system message and a user message,
     * followed by the generation prompt of the chat template, such as {@code <|im_start|>assistant\n} in ChatML.
     * The model's GGUF file holds the chat template; llama.cpp uses a generic template for a file without one.
     */
    String applyChatTemplate(Optional<String> systemMessage, String userMessage, Optional<Instant> deadline);

    /** Returns the model's token ids of the text, without special tokens such as start and end tokens. */
    int[] tokenize(String text, Optional<Instant> deadline);

    /** Returns the text of the token ids. */
    String detokenize(int[] tokens, Optional<Instant> deadline);

    /** Releases the model. */
    @Override
    void close();

}
