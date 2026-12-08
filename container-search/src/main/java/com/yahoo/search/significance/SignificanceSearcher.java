// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.significance;

import java.util.Locale;

import com.yahoo.component.annotation.Inject;
import com.yahoo.component.chain.dependencies.Before;
import com.yahoo.component.chain.dependencies.Provides;
import com.yahoo.language.Language;
import com.yahoo.language.significance.SignificanceModel;
import com.yahoo.language.significance.SignificanceModelRegistry;
import com.yahoo.prelude.query.CompositeItem;
import com.yahoo.prelude.query.DocumentFrequency;
import com.yahoo.prelude.query.Item;
import com.yahoo.prelude.query.NullItem;
import com.yahoo.prelude.query.WordAlternativesItem;
import com.yahoo.prelude.query.WordItem;
import com.yahoo.search.Query;
import com.yahoo.search.Result;
import com.yahoo.search.Searcher;
import com.yahoo.search.result.ErrorMessage;
import com.yahoo.search.schema.RankProfile;
import com.yahoo.search.schema.Schema;
import com.yahoo.search.schema.SchemaInfo;
import com.yahoo.search.searchchain.Execution;

import java.util.HashSet;
import java.util.Optional;
import java.util.TreeSet;
import java.util.logging.Logger;
import java.util.stream.Collectors;

import static com.yahoo.prelude.querytransform.StemmingSearcher.STEMMING;

/**
 * Sets significance values on word items in the query tree.
 *
 * @author Marius Arhaug
 */
@Provides(SignificanceSearcher.SIGNIFICANCE)
@Before(STEMMING)
public class SignificanceSearcher extends Searcher {

    public final static String SIGNIFICANCE = "Significance";

    private static final Logger log = Logger.getLogger(SignificanceSearcher.class.getName());

    /**
     * The character between the words of a word alternatives item in the key of their shared
     * entry in a significance model. The key is the item's words in lower case, in their natural
     * String order, joined by this character.
     */
    private static final String ALTERNATIVES_SEPARATOR = "\u001F";

    private final SignificanceModelRegistry significanceModelRegistry;
    private final SchemaInfo schemaInfo;

    @Inject
    public SignificanceSearcher(SignificanceModelRegistry significanceModelRegistry, SchemaInfo schemaInfo) {
        this.significanceModelRegistry = significanceModelRegistry;
        this.schemaInfo = schemaInfo;
    }

    @Override
    public Result search(Query query, Execution execution) {
        var ranking = query.getRanking();
        var rankProfileName = query.getRanking().getProfile();

        Optional<Boolean> useSignificanceModelOverride = ranking.getSignificance().getUseModel();

        if (useSignificanceModelOverride.isPresent() && !useSignificanceModelOverride.get())
            return execution.search(query);
        if (useSignificanceModelOverride.isPresent())
            return calculateAndSetSignificance(query, execution);

        // Determine significance setup per schema for the given rank profile
        var perSchemaSetup = schemaInfo.newSession(query).schemas().stream()
                                       .collect(Collectors.toMap(Schema::name,
                                                                 schema ->
                                                                         // Fallback to disabled if the rank profile is not found in the schema
                                                                         // This will result in a failure later (in a "backend searcher") anyway.
                                                                         Optional.ofNullable(schema.rankProfiles().get(rankProfileName))
                                                                                 .map(RankProfile::useSignificanceModel).orElse(false)));
        var uniqueSetups = new HashSet<>(perSchemaSetup.values());

        // Fail if the significance setup for the selected schemas are conflicting
        if (uniqueSetups.size() > 1) {
            var result = new Result(query);
            result.hits().addError(
                    ErrorMessage.createIllegalQuery(
                            String.format(Locale.ROOT,
                                          "Inconsistent 'significance' configuration for the rank profile '%s' in the schemas %s. " +
                                          "Use 'restrict' to limit the query to a subset of schemas " +
                                          "(https://docs.vespa.ai/en/basics/schemas.html#multiple-schemas). " +
                                          "Specify same 'significance' configuration for all selected schemas " +
                                          "(https://docs.vespa.ai/en/reference/schemas/schemas.html#significance).",
                                          rankProfileName, perSchemaSetup.keySet())));
            return result;
        }

        if (perSchemaSetup.isEmpty()) return execution.search(query);
        var useSignificanceModel = uniqueSetups.iterator().next();
        if (!useSignificanceModel) return execution.search(query);
        return calculateAndSetSignificance(query, execution);
    }

    private Result calculateAndSetSignificance(Query query, Execution execution) {
        try {
            var defaultModel = getSignificanceModelFromQueryLanguage(query);
            var defaultLanguage = query.getModel().getParsingLanguage();
            setIdf(query.getModel().getQueryTree().getRoot(), defaultLanguage, defaultModel);
            return execution.search(query);
        } catch (IllegalArgumentException e) {
            var result = new Result(query);
            result.hits().addError(ErrorMessage.createIllegalQuery(e.getMessage()));
            return result;
        }
    }

    /**
     * Returns the model to use:
     * - When language is explicitly tagged on query
     *   - Use language if available from the model registry, fail otherwise.
     *   - If “un” try both “un” and “en”.
     * - When language is implicitly detected
     *   - Use language if available from the model registry. Fallback to “un” then “en”, fail if none are available.
     */
    private SignificanceModel getSignificanceModelFromQueryLanguage(Query query) throws IllegalArgumentException {
        Language explicitLanguage = query.getModel().getLanguage();
        Language implicitLanguage = query.getModel().getParsingLanguage();

        if (explicitLanguage == null && implicitLanguage == null)
            throw new IllegalArgumentException("No language found in query");

        if (explicitLanguage != null) {
            if (explicitLanguage == Language.UNKNOWN)
                return handleFallBackToUnknownLanguage();
            var model = significanceModelRegistry.getModel(explicitLanguage);
            if (model.isEmpty())
                throw new IllegalArgumentException("No significance model available for set language " + explicitLanguage);
            return model.get();
        }

        var model = significanceModelRegistry.getModel(implicitLanguage);
        return model.orElseGet(this::handleFallBackToUnknownLanguage);
    }

    private SignificanceModel handleFallBackToUnknownLanguage() throws IllegalArgumentException {
        var unknownModel = significanceModelRegistry.getModel(Language.UNKNOWN);
        var englishModel = significanceModelRegistry.getModel(Language.ENGLISH);

        if (unknownModel.isEmpty() && englishModel.isEmpty())
            throw new IllegalArgumentException("No significance model available for unknown or english language");

        return unknownModel.orElseGet(englishModel::get);
    }

    private void setIdf(Item item, Language defaultLanguage, SignificanceModel defaultModel) {
        if (item == null || item instanceof NullItem) return;
        var language = item.getLanguage() == Language.UNKNOWN ? defaultLanguage : item.getLanguage();
        var model = significanceModelRegistry.getModel(language).orElse(defaultModel);
        switch (item) {
            case WordItem wordItem -> setIdf(wordItem, model);
            case WordAlternativesItem alternativesItem -> setIdf(alternativesItem, model);
            case CompositeItem compositeItem -> compositeItem.items().forEach(child -> setIdf(child, language, defaultModel));
            default -> {}
        }
    }

    private void setIdf(WordItem word, SignificanceModel model) {
        if (word.getDocumentFrequency().isPresent() || word.hasExplicitSignificance()) return;

        var documentFrequency = model.documentFrequency(word.getWord().toLowerCase(Locale.ROOT));
        word.setDocumentFrequency(new DocumentFrequency(documentFrequency.frequency(), documentFrequency.corpusSize()));
    }

    private void setIdf(WordAlternativesItem alternativesItem, SignificanceModel model) {
        if (alternativesItem.getDocumentFrequency().isPresent() || alternativesItem.hasExplicitSignificance()) return;
        // Use the values from the most frequent alternative.
        // If a values is provided from the combined alternatives, it will always be at least as frequent
        // as the most frequent alternative.
        var alternatives = new TreeSet<String>();
        for (var alternative : alternativesItem.getAlternatives())
            alternatives.add(alternative.word.toLowerCase(Locale.ROOT));

        var combinedDocumentFrequency = model.documentFrequency(String.join(ALTERNATIVES_SEPARATOR, alternatives));
        if (combinedDocumentFrequency.frequency() > 1) { // is present
            alternativesItem.setDocumentFrequency(DocumentFrequency.from(combinedDocumentFrequency));
        }
        else {
            com.yahoo.language.significance.DocumentFrequency bestFrequency = null;
            for (var alternative : alternatives) {
                var documentFrequency = model.documentFrequency(alternative);
                if (bestFrequency == null || documentFrequency.frequency() > bestFrequency.frequency())
                    bestFrequency = documentFrequency;
            }
            if (bestFrequency != null)
                alternativesItem.setDocumentFrequency(DocumentFrequency.from(bestFrequency));
        }
    }

}
