// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.xml;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.component.ComponentId;
import com.yahoo.vespa.model.VespaModel;
import com.yahoo.vespa.model.container.component.GgufEmbedder;
import com.yahoo.vespa.model.test.utils.VespaModelCreatorWithMockPkg;
import org.junit.jupiter.api.Test;

import java.util.List;

import static ai.vespa.embedding.config.GgufEmbedderConfig.PromptTemplate.Destination.Enum.ALL;
import static ai.vespa.embedding.config.GgufEmbedderConfig.PromptTemplate.Destination.Enum.DOCUMENT;
import static ai.vespa.embedding.config.GgufEmbedderConfig.PromptTemplate.Destination.Enum.QUERY;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the prompt templates, chat template and system prompt of the GGUF embedder.
 *
 * @author ingridhabrekke
 */
public class GgufPromptTemplateTest {

    @Test
    void prompt_templates_chat_template_and_system_prompts_reach_the_config() {
        var config = config("""
                <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                <chat-template/>
                <system-prompt>
                    <query>Find documents that answer the question.</query>
                    <document>Describe the document's content.</document>
                </system-prompt>
                <prompt-template>
                    <query>task: search result | query: {text}</query>
                    <document>title: none | text: {text}</document>
                </prompt-template>
                <prompt-template>
                    <query>task: search result | query: {text} {image}</query>
                    <document>title: none | text: {text} {image}</document>
                </prompt-template>
                <prompt-template>{image}</prompt-template>
                """);

        assertTrue(config.chatTemplate());
        assertEquals("Find documents that answer the question.", config.systemPromptQuery());
        assertEquals("Describe the document's content.", config.systemPromptDocument());
        assertEquals(List.of(QUERY, DOCUMENT, QUERY, DOCUMENT, ALL),
                     config.promptTemplate().stream().map(GgufEmbedderConfig.PromptTemplate::destination).toList());
        assertEquals(List.of("task: search result | query: {text}", "title: none | text: {text}",
                             "task: search result | query: {text} {image}", "title: none | text: {text} {image}", "{image}"),
                     config.promptTemplate().stream().map(GgufEmbedderConfig.PromptTemplate::template).toList());
    }

    @Test
    void system_prompt_without_children_is_for_both_destinations_and_one_child_leaves_the_other_empty() {
        var both = config("""
                <chat-template/>
                <system-prompt>Represent the user's input.</system-prompt>
                """);
        assertEquals("Represent the user's input.", both.systemPromptQuery());
        assertEquals("Represent the user's input.", both.systemPromptDocument());

        // A chat template may be used with <prepend>, which then goes into the user message
        var queryOnly = config("""
                <chat-template/>
                <system-prompt><query>Find documents that answer the question.</query></system-prompt>
                <prepend><query>query: </query></prepend>
                """);
        assertEquals("Find documents that answer the question.", queryOnly.systemPromptQuery());
        assertEquals("", queryOnly.systemPromptDocument());
        assertEquals("query: ", queryOnly.prependQuery());
    }

    @Test
    void templates_keep_whitespace_and_special_tokens_written_in_cdata() {
        var config = config("""
                <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                <prompt-template><![CDATA[<|im_start|>user
                {image}Describe the image.<|im_end|>
                ]]></prompt-template>
                <prompt-template>Query: {text}</prompt-template>
                """);

        assertEquals(List.of("<|im_start|>user\n{image}Describe the image.<|im_end|>\n", "Query: {text}"),
                     config.promptTemplate().stream().map(GgufEmbedderConfig.PromptTemplate::template).toList());
    }

    @Test
    void invalid_prompt_options_fail_deployment() {
        assertFails("<prompt-template>{text} and {query}</prompt-template>",
                    "Prompt template '{text} and {query}' has the unknown placeholder {query}: the placeholders are {text} and {image}");
        assertFails("<prompt-template>{text} {text}</prompt-template>",
                    "Prompt template '{text} {text}' has the placeholder {text} more than once");
        assertFails("<prompt-template>query: </prompt-template>",
                    "Prompt template 'query: ' has no placeholder: it must have {text}, {image} or both");
        assertFails("""
                    <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                    <prompt-template><query>{text}</query><document>{text} {image}</document></prompt-template>
                    """,
                    "The query and document templates of a <prompt-template> must have the same placeholders, " +
                    "but the query template has text and the document template has text and image");
        assertFails("""
                    <prompt-template><query>query: {text}</query></prompt-template>
                    <prompt-template><query>Query: {text}</query></prompt-template>
                    """,
                    "There are two prompt templates for text queries");
        assertFails("<prompt-template>{text}</prompt-template><prompt-template>passage: {text}</prompt-template>",
                    "There are two prompt templates for text");
        assertFails("<prepend><query>query: </query></prepend><prompt-template>{text}</prompt-template>",
                    "A GGUF embedder cannot have both <prepend> and <prompt-template>: put the prefix into the prompt templates");
        assertFails("""
                    <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                    <image-first>true</image-first>
                    <prompt-template>{image} {text}</prompt-template>
                    """,
                    "A GGUF embedder cannot have both <image-first> and <prompt-template>: " +
                    "the position of {image} in the prompt templates sets the order");
        assertFails("<system-prompt><query>Find documents.</query></system-prompt>",
                    "A GGUF embedder with <system-prompt> must have <chat-template/>, " +
                    "since the system prompt is a message of the chat template");
        assertFails("<prompt-template>{image}</prompt-template>",
                    "Prompt template '{image}' has {image}, but the GGUF embedder has no <multimodal-projector>");
        for (var invalidXml : List.of("<chat-template/><system-prompt>Represent the input.<query>Find.</query></system-prompt>",
                                      "<chat-template>true</chat-template>")) {
            var e = assertThrows(IllegalArgumentException.class, () -> model(invalidXml));
            assertTrue(e.getMessage().startsWith("Invalid XML according to XML schema"), e.getMessage());
        }
    }

    private static void assertFails(String elements, String message) {
        var e = assertThrows(IllegalArgumentException.class, () -> model(elements));
        assertEquals(message, e.getMessage());
    }

    private static GgufEmbedderConfig config(String elements) {
        var cluster = model(elements).getContainerClusters().get("container");
        var embedder = (GgufEmbedder) cluster.getComponentsMap().get(new ComponentId("gguf"));
        var builder = new GgufEmbedderConfig.Builder();
        embedder.getConfig(builder);
        return builder.build();
    }

    private static VespaModel model(String elements) {
        var services = """
                <services version="1.0">
                  <container id="container" version="1.0">
                    <component id="gguf" type="gguf-embedder">
                      <transformer-model url="https://example.invalid/model.gguf"/>
                      %s
                    </component>
                  </container>
                </services>
                """.formatted(elements);
        return new VespaModelCreatorWithMockPkg(null, services).create();
    }

}
