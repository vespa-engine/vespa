// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package ai.vespa.embedding;

import com.yahoo.language.process.Embedder.Modality;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The layout of an embedder input: fixed text around the placeholders {text} and {image}, each at most once.
 * The modalities of a template are the placeholders it holds.
 *
 * @author ingridhabrekke
 */
record PromptTemplate(List<Part> parts) {

    /** Fixed text, or the place of the input's text or image. */
    sealed interface Part permits Literal, Slot { }

    record Literal(String text) implements Part { }

    record Slot(Modality modality) implements Part { }

    /** The text before and after a part of a prompt, such as an image or a user message. */
    record Split(String textBefore, String textAfter) { }

    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([A-Za-z_][A-Za-z0-9_-]*)}");

    PromptTemplate {
        parts = List.copyOf(parts);
    }

    /**
     * Parses a template such as {@code "task: search result | query: {text}"}.
     *
     * @throws IllegalArgumentException if the template has an unknown or repeated placeholder, or none
     */
    static PromptTemplate parse(String template) {
        var parts = new ArrayList<Part>();
        var matcher = PLACEHOLDER.matcher(template);
        int end = 0;
        while (matcher.find()) {
            var modality = switch (matcher.group(1)) {
                case "text" -> Modality.TEXT;
                case "image" -> Modality.IMAGE;
                default -> throw new IllegalArgumentException("Prompt template '" + template + "' has the unknown placeholder " +
                                                              matcher.group() + ": the placeholders are {text} and {image}");
            };

            parts.add(new Literal(template.substring(end, matcher.start())));
            parts.add(new Slot(modality));
            end = matcher.end();
        }
        parts.add(new Literal(template.substring(end)));

        var result = new PromptTemplate(parts);
        if (result.modalities().isEmpty())
            throw new IllegalArgumentException("Prompt template '" + template + "' has no placeholder: " +
                                               "it must have {text}, {image} or both");
        if (result.modalities().size() != parts.stream().filter(part -> part instanceof Slot).count())
            throw new IllegalArgumentException("Prompt template '" + template + "' has a placeholder more than once");

        return result;
    }

    Set<Modality> modalities() {
        var modalities = EnumSet.noneOf(Modality.class);
        for (var part : parts)
            if (part instanceof Slot slot) modalities.add(slot.modality());
        return modalities;
    }

    /** Returns this template with the prefix before it and the suffix after it. */
    PromptTemplate wrap(String prefix, String suffix) {
        var wrapped = new ArrayList<Part>();
        wrapped.add(new Literal(prefix));
        wrapped.addAll(parts);
        wrapped.add(new Literal(suffix));
        return new PromptTemplate(wrapped);
    }

    /** Returns the fixed text of this template, as the template text with the placeholders removed. */
    String fixedText() {
        var text = new StringBuilder();
        for (var part : parts)
            if (part instanceof Literal literal) text.append(literal.text());
        return text.toString();
    }

    /** Returns this template with the text in the place of {text}, for a template without {image}. */
    String render(String text) {
        if (modalities().contains(Modality.IMAGE))
            throw new IllegalStateException("A template with {image} renders to the text before and after the image");
        return renderParts(parts, text);
    }

    /** Returns the text before and after {image} of this template, with the text in the place of {text}. */
    Split renderAroundImage(String text) {
        for (int i = 0; i < parts.size(); i++) {
            if (parts.get(i) instanceof Slot slot && slot.modality() == Modality.IMAGE)
                return new Split(renderParts(parts.subList(0, i), text), renderParts(parts.subList(i + 1, parts.size()), text));
        }
        throw new IllegalStateException("This template has no {image}");
    }

    /** Returns this template as written, such as {@code "query: {text}"}. */
    @Override
    public String toString() {
        var result = new StringBuilder();
        for (var part : parts) {
            if (part instanceof Literal literal) result.append(literal.text());
            else if (part instanceof Slot slot) result.append(switch (slot.modality()) {
                case TEXT -> "{text}";
                case IMAGE -> "{image}";
            });
        }
        return result.toString();
    }

    private static String renderParts(List<Part> parts, String text) {
        var result = new StringBuilder();
        for (var part : parts) {
            if (part instanceof Literal literal) result.append(literal.text());
            else if (part instanceof Slot slot && slot.modality() == Modality.TEXT) result.append(text);
        }
        return result.toString();
    }

}
