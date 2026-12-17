// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.vespa.model.container.xml;

import ai.vespa.embedding.config.GgufEmbedderConfig;
import com.yahoo.component.ComponentId;
import com.yahoo.vespa.model.VespaModel;
import com.yahoo.vespa.model.container.component.GgufEmbedder;
import com.yahoo.vespa.model.test.utils.VespaModelCreatorWithMockPkg;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests the prompt templates, chat template and system prompt of the GGUF embedder.
 *
 * @author ingridhabrekke
 * @author glebashnik
 */
public class GgufPromptTemplateTest {

    private static final String EMBEDDER = "GGUF embedder 'gguf' in cluster 'container': ";
    private static final String FOR_BOTH = "a <prompt-template> without <query> and <document> is for both queries and documents";

    @Test
    void prompt_templates_chat_template_and_system_prompts_reach_the_config() {
        var config = config("""
                <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                <apply-chat-template>true</apply-chat-template>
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

        assertTrue(config.applyChatTemplate());
        assertFalse(config("<apply-chat-template>false</apply-chat-template>").applyChatTemplate());
        assertEquals("Find documents that answer the question.", config.systemPromptQuery());
        assertEquals("Describe the document's content.", config.systemPromptDocument());
        // A template without <query> and <document> is in the templates of both destinations
        assertEquals(List.of("task: search result | query: {text}", "task: search result | query: {text} {image}", "{image}"),
                     config.promptTemplateQuery());
        assertEquals(List.of("title: none | text: {text}", "title: none | text: {text} {image}", "{image}"),
                     config.promptTemplateDocument());
    }

    @Test
    void system_prompt_without_children_is_for_both_destinations_and_one_child_leaves_the_other_empty() {
        var both = config("""
                <apply-chat-template>true</apply-chat-template>
                <system-prompt>Represent the user's input.</system-prompt>
                """);
        assertEquals("Represent the user's input.", both.systemPromptQuery());
        assertEquals("Represent the user's input.", both.systemPromptDocument());

        var queryOnly = config("""
                <apply-chat-template>true</apply-chat-template>
                <system-prompt><query>Find documents that answer the question.</query></system-prompt>
                """);
        assertEquals("Find documents that answer the question.", queryOnly.systemPromptQuery());
        assertEquals("", queryOnly.systemPromptDocument());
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
                     config.promptTemplateQuery());
    }

    @Test
    void prepend_becomes_prompt_templates_for_both_destinations() {
        var textOnly = config("<prepend><query>query: </query></prepend>");
        var withProjector = config("""
                <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                <prepend><query>query: </query><document>passage: </document></prepend>
                """);
        var braces = config("<prepend><query>{\"task\": \"search\"} </query></prepend>");

        assertEquals(List.of("query: {text}"), textOnly.promptTemplateQuery());
        assertEquals(List.of("{text}"), textOnly.promptTemplateDocument());
        assertEquals(List.of("query: {text}", "query: {image}", "query: {text} {image}"), withProjector.promptTemplateQuery());
        assertEquals(List.of("passage: {text}", "passage: {image}", "passage: {text} {image}"),
                     withProjector.promptTemplateDocument());
        assertEquals(List.of("{\"task\": \"search\"} {text}"), braces.promptTemplateQuery());
    }

    @Test
    void invalid_prompt_options_fail_deployment() {
        assertFails("<prompt-template>{text} and {query}</prompt-template>",
                    EMBEDDER + "prompt template '{text} and {query}' has the unknown placeholder {query}: " +
                    "the placeholders are {text} and {image}");
        assertFails("<prompt-template>{text} {text}</prompt-template>",
                    EMBEDDER + "prompt template '{text} {text}' has the placeholder {text} more than once");
        assertFails("<prompt-template>query: </prompt-template>",
                    EMBEDDER + "prompt template 'query: ' has no placeholder: it must have {text}, {image} or both");
        assertFails("""
                    <multimodal-projector url="https://example.invalid/mmproj.gguf"/>
                    <prompt-template><query>{text}</query><document>{text} {image}</document></prompt-template>
                    """,
                    EMBEDDER + "the query and document templates of a <prompt-template> must have the same placeholders, " +
                    "but the query template has text and the document template has text and image");
        assertFails("<prompt-template><query>{query}</query><document>{text}</document></prompt-template>",
                    EMBEDDER + "the query and document templates of a <prompt-template> must have the same placeholders, " +
                    "but the query template has no {text} or {image} and the document template has text");
        assertFails("""
                    <prompt-template><query>query: {text}</query></prompt-template>
                    <prompt-template><query>Query: {text}</query></prompt-template>
                    """,
                    EMBEDDER + "there is more than one prompt template for text queries");
        assertFails("<prompt-template>{text}</prompt-template><prompt-template>passage: {text}</prompt-template>",
                    EMBEDDER + "there is more than one prompt template for text inputs: " + FOR_BOTH);
        // A template for both destinations conflicts with a template for queries with the same placeholders
        assertFails("<prompt-template>Passage: {text}</prompt-template><prompt-template><query>Query: {text}</query></prompt-template>",
                    EMBEDDER + "there is more than one prompt template for text queries: " + FOR_BOTH);
        assertFails("<system-prompt><query>Find documents.</query></system-prompt>",
                    EMBEDDER + "<system-prompt> needs <apply-chat-template>true</apply-chat-template>, " +
                    "since the system prompt is a message of the chat template");
        assertFails("<prepend><query>query: </query></prepend><prompt-template>{text}</prompt-template>",
                    EMBEDDER + "<prepend> and <prompt-template> cannot be combined: put the prefix into the prompt templates");
        assertFails("<prepend><query>Represent {this}: </query></prepend>",
                    EMBEDDER + "the <prepend> prefix 'Represent {this}: ' cannot contain {this}, " +
                    "since prompt templates read it as a placeholder");
        assertFails("<prepend><document>{text}: </document></prepend>",
                    EMBEDDER + "the <prepend> prefix '{text}: ' cannot contain {text}, since prompt templates read it as a placeholder");
        assertFails("<prompt-template>{image}</prompt-template>",
                    EMBEDDER + "prompt template '{image}' has {image}, but there is no <multimodal-projector>");
        for (var invalidXml : List.of("<apply-chat-template>true</apply-chat-template>" +
                                      "<system-prompt>Represent the input.<query>Find.</query></system-prompt>",
                                      "<apply-chat-template/>",
                                      "<image-first>true</image-first>")) {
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
