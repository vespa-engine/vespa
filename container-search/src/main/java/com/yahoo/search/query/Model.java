// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.search.query;

import com.yahoo.language.Language;
import com.yahoo.language.Linguistics;
import com.yahoo.language.LocaleFactory;
import com.yahoo.prelude.query.CompositeItem;
import com.yahoo.prelude.query.Item;
import com.yahoo.prelude.query.LabelWrapperItem;
import com.yahoo.prelude.query.NullItem;
import com.yahoo.prelude.query.SameElementItem;
import com.yahoo.prelude.query.TaggableItem;
import com.yahoo.processing.IllegalInputException;
import com.yahoo.processing.request.CompoundName;
import com.yahoo.search.Query;
import com.yahoo.search.query.profile.types.QueryProfileFieldType;
import com.yahoo.search.schema.SchemaInfo;
import com.yahoo.search.query.parser.Parsable;
import com.yahoo.search.query.parser.Parser;
import com.yahoo.search.query.parser.ParserEnvironment;
import com.yahoo.search.query.parser.ParserFactory;
import com.yahoo.search.query.profile.types.FieldDescription;
import com.yahoo.search.query.profile.types.QueryProfileType;
import com.yahoo.search.searchchain.Execution;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import static com.yahoo.text.Lowercase.toLowerCase;

/**
 * The parameters defining the recall of a query.
 *
 * @author Arne Bergene Fossaa
 * @author bratseth
 */
public class Model implements Cloneable {

    /** The type representing the property arguments consumed by this */
    private static final QueryProfileType argumentType;
    private static final CompoundName argumentTypeName;

    public static final String MODEL = "model";
    public static final String PROGRAM = "program";
    public static final String QUERY_STRING = "queryString";
    public static final String TYPE = "type";
    public static final String FILTER = "filter";
    public static final String DEFAULT_INDEX = "defaultIndex";
    public static final String LANGUAGE = "language";
    public static final String LOCALE = "locale";
    public static final String ENCODING = "encoding";
    public static final String SOURCES = "sources";
    public static final String SEARCH_GROUP = "searchGroup";
    public static final String SEARCH_PATH = "searchPath";
    public static final String RESTRICT = "restrict";

    static {
        argumentType = new QueryProfileType(MODEL);
        argumentType.setStrict(true);
        argumentType.setBuiltin(true);
        //argumentType.addField(new FieldDescription(PROGRAM, "string", "yql")); // TODO: Custom type
        argumentType.addField(new FieldDescription(QUERY_STRING, "string", "query"));
        argumentType.addField(new FieldDescription(FILTER, "string","filter"));
        argumentType.addField(new FieldDescription(DEFAULT_INDEX, "string", "default-index"));
        argumentType.addField(new FieldDescription(LANGUAGE, "string", "language lang"));
        argumentType.addField(new FieldDescription(LOCALE, "string", "locale"));
        argumentType.addField(new FieldDescription(ENCODING, "string", "encoding"));
        argumentType.addField(new FieldDescription(SOURCES, "string", "sources search"));
        argumentType.addField(new FieldDescription(SEARCH_GROUP, "integer", "searchgroup"));
        argumentType.addField(new FieldDescription(SEARCH_PATH, "string", "searchpath"));
        argumentType.addField(new FieldDescription(RESTRICT, "string", "restrict"));
        argumentType.addField(new FieldDescription(TYPE, new QueryProfileFieldType(QueryType.getArgumentType()), "type"));
        argumentType.freeze();
        argumentTypeName = CompoundName.from(argumentType.getId().getName());
    }

    public static QueryProfileType getArgumentType() { return argumentType; }

    /** The name of the query property used for generating hit count estimate queries. */
    public static final CompoundName ESTIMATE = CompoundName.from("hitcountestimate"); // TODO: Cleanup

    private String encoding = null;
    private String queryString = "";
    private String filter = null;
    private Language language = null;
    private Locale locale = null;
    private QueryTree queryTree = null; // The query tree to execute. This is lazily created from the program
    private String defaultIndex = null;
    private QueryType type = QueryType.from(Query.Type.WEAKAND);
    private Query parent;
    private Set<String> sources = new LinkedHashSet<>();
    private Set<String> excludedSources = new LinkedHashSet<>();
    private Set<String> restrict = new LinkedHashSet<>();
    private Integer searchGroup;
    private String searchPath;
    private String documentDbName = null;
    private Execution execution = new Execution(new Execution.Context(null,
                                                                      null,
                                                                      SchemaInfo.empty(),
                                                                      null,
                                                                      null,
                                                                      null,
                                                                      Runnable::run));

    public Model(Query query) {
        setParent(query);
    }

    public Language getParsingLanguage() {
        return getParsingLanguage(queryString);
    }

    /**
     * Gets the language to use for parsing. If this is explicitly set in the model, that language is returned.
     * Otherwise, if a query tree is already produced and any node in it specifies a language the first such
     * node encountered in a depth first
     * left to right search is returned. Otherwise the language is guessed from the query string.
     * If this does not yield an actual language, English is returned as the default.
     *
     * @return the language determined, never null
     */
    // Per-clause language is supported: searchers (StemmingSearcher, NormalizingSearcher,
    // CJKSearcher, SignificanceSearcher) check item.getLanguage() at each node,
    // using this as fallback for query branches where no item specifies a language.
    public Language getParsingLanguage(String languageDetectionText) {
        Language language = getLanguage();
        if (language != null) return language;

        language = Language.fromEncoding(encoding);
        if (language != Language.UNKNOWN) return language;

        // If we have no user-supplied text to detect from, use the language detected from any query item
        if (languageDetectionText.isEmpty() && queryTree != null)
            language = languageBelow(queryTree);
        if (language != Language.UNKNOWN) return language;

        Linguistics linguistics = execution.context().getLinguistics();
        if (linguistics != null)
            language = linguistics.getDetector().detect(languageDetectionText, null).getLanguage(); // TODO: Set language if detected
        if (language != Language.UNKNOWN) return language;

        return Language.ENGLISH;
    }

    private Language languageBelow(Item item) {
        if (item.getLanguage() != Language.UNKNOWN) return item.getLanguage();
        if (item instanceof CompositeItem) {
            for (Iterator<Item> i = ((CompositeItem) item).getItemIterator(); i.hasNext(); ) {
                Language childLanguage = languageBelow(i.next());
                if (childLanguage != Language.UNKNOWN) return childLanguage;
            }
        }
        return Language.UNKNOWN;
    }

    /** Returns the explicitly set parsing language of this query model, or null if none */
    public Language getLanguage() { return language; }

    /** Explicitly sets the language to be used during parsing */
    public void setLanguage(Language language) { this.language = language; }

    /**
     * Explicitly sets the language to be used during parsing. The argument is first normalized by replacing
     * underscores with hyphens (to support locale strings being used as RFC 5646 language tags), and then forwarded to
     * {@link #setLocale(String)} so that the Locale information of the tag is preserved.
     *
     * @param language The language string to parse.
     * @see #getLanguage()
     * @see #setLocale(String)
     */
    public void setLanguage(String language) {
        setLocale(language.replace("_", "-"));
    }

    /**
     * Returns the explicitly set parsing locale of this query model, or null if none.
     *
     * @return the locale of this
     * @see #setLocale(Locale)
     */
    public Locale getLocale() {
        return locale;
    }

    /**
     * Explicitly sets the locale to be used during parsing. This method also calls {@link #setLanguage(Language)}
     * with the corresponding {@link Language} instance.
     *
     * @param locale the locale to set
     * @see #getLocale()
     * @see #setLanguage(Language)
     */
    public void setLocale(Locale locale) {
        this.locale = locale;
        setLanguage(Language.fromLocale(locale));
    }

    /**
     * Explicitly sets the locale to be used during parsing. This creates a Locale instance from the given language
     * tag, and passes that to {@link #setLocale(Locale)}.
     *
     * @param languageTag the language tag to parse
     * @see #setLocale(Locale)
     */
    public void setLocale(String languageTag) {
        setLocale(LocaleFactory.fromLanguageTag(languageTag));
    }

    /** Returns the encoding used in the query as a lowercase string */
    public String getEncoding() { return encoding; }

    /** Sets the encoding which was used in the received query string */
    public void setEncoding(String encoding) {
        this.encoding = toLowerCase(encoding);
    }

    /**
     * Sets the number of the content group this query should prefer when possible.
     * This is useful to pin subsequent queries in pagination to the same group.
     * The value of this parameter is then obtained from the searchGroup value in the
     * fields of the top level result.
     * <p>
     * This is a soft preference: When the preferred group is out of rotation,
     * fully loaded, or non-existent, another group
     * will be used by this query such that results are still returned.
     *
     * @param searchGroup the index of the group to use, or null for no preference
     */
    public void setSearchGroup(Integer searchGroup) { this.searchGroup = searchGroup; }

    public Integer getSearchGroup() { return searchGroup; }

    /** Sets the path for which content nodes this query should go to - see  */
    public void setSearchPath(String searchPath) { this.searchPath = searchPath; }

    public String getSearchPath() { return searchPath; }

    /**
     * Set the query from a string. This will not be parsed into a query tree until that tree is attempted accessed.
     * Note that setting this will clear the current query tree. Usually, this should <i>not</i> be modified -
     * changes to the query should be implemented as modifications on the query tree structure.
     * <p>
     * Passing null causes this to be set to an empty string.
     */
    public void setQueryString(String queryString) {
        if (queryString == null) queryString="";
        this.queryString = queryString;
        clearQueryTree();
    }

    /**
     * Returns the query string which caused the original query tree of this model to come about.
     * Note that changes to the query tree are <b>not</b> reflected in this query string.
     *
     * @return the original (or reassigned) query string - never null
     */
    public String getQueryString() { return queryString; }

    /**
     * Returns the query as an object structure. Remember to have the correct Query.Type set.
     * This causes parsing of the query string if it has changed since this was last called
     * (i.e. query parsing is lazy).
     */
    public QueryTree getQueryTree() {
        return getQueryTree(true);
    }

    /**
     * Returns the query as an object structure.
     *
     * @param parse if true, the query string is parsed into a query tree if it is currently null,
     *              if false, the query string is ignored and the query tree is initialized to
     *              an empty root if it's currently null.
     */
    public QueryTree getQueryTree(boolean parse) {
        if (queryTree == null) {
            queryTree = parse ? parse() : new QueryTree();
            if (parse)
                traceParsing();
        }
        return queryTree;
    }

    private QueryTree parse() {
        try {
            Parser parser = ParserFactory.newInstance(type, ParserEnvironment.fromExecutionContext(execution.context()));
            return parser.parse(Parsable.fromQueryModel(this));
        }
        catch (IllegalArgumentException e) {
            throw new IllegalInputException("Failed parsing query", e);
        }
    }

    private void traceParsing() {
        if (queryTree.getRoot() == null || queryTree.getRoot() instanceof NullItem)
            parent.trace("Query parsing deferred", 5);
        else if (parent.getTrace().getLevel() >= 2)
            parent.trace("Query parsed to: " + parent.yqlRepresentation(), 2);
    }

    /**
     * Clears the parsed query such that it will be created anew from the textual representation
     * (a query string or 'select where' expression) on the next access.
     */
    public void clearQueryTree() {
        queryTree = null;
    }

    /**
     * Returns the filter string set for this query.
     * The filter is included in the query tree at the time the query tree is parsed
     */
    public String getFilter() { return filter; }

    /**
     * Sets the filter string set for this query.
     * The filter is included in the query tree at the time the query tree is parsed.
     * Setting this does <i>not</i> cause the query to be reparsed.
     */
    public void setFilter(String filter) {  this.filter = filter; }

    /**
     * Returns the default index for this query.
     * The default index is taken into account at the time the query tree is parsed.
     */
    public String getDefaultIndex() { return defaultIndex; }

    /**
     * Sets the default index for this query.
     * The default index is taken into account at the time the query tree is parsed.
     * Setting this does <i>not</i> cause the query to be reparsed.
     */
    public void setDefaultIndex(String defaultIndex) { this.defaultIndex = defaultIndex; }

    /**
     * Returns the query type of for this query.
     * The type is taken into account at the time the query tree is parsed.
     */
    public Query.Type getType() { return type.getType(); }

    /**
     * Returns the detailed query type of for this query.
     * The type is taken into account at the time the query tree is parsed.
     */
    public QueryType getQueryType() { return type; }

    /**
     * Sets the query type of this query to the QueryType of the given type
     * (such that any QueryType settings are deplaced by this).
     * The type is taken into account at the time the query tree is parsed.
     * Setting this does <i>not</i> cause the query to be reparsed.
     */
    public void setType(Query.Type type) { this.type = QueryType.from(type); }

    /**
     * Sets the query type of this query.
     * The type is taken into account at the time the query tree is parsed.
     * Setting this does <i>not</i> cause the query to be reparsed.
     */
    public void setType(QueryType type) { this.type = type; }

    /**
     * Sets the query type of this query.
     * The type is taken into account at the time the query tree is parsed.
     * Setting this does <i>not</i> cause the query to be reparsed.
     */
    public void setType(String typeString) { this.type = QueryType.from(Query.Type.getType(typeString)); }

    @Override
    public boolean equals(Object o) {
        if ( ! (o instanceof Model other)) return false;

        if ( ! Objects.equals(other.encoding, this.encoding)) return false;
        if ( ! Objects.equals(other.language, this.language)) return false;
        if ( ! Objects.equals(other.searchGroup, this.searchGroup)) return false;
        if ( ! Objects.equals(other.searchPath, this.searchPath)) return false;
        if ( ! Objects.equals(other.sources, this.sources)) return false;
        if ( ! Objects.equals(other.excludedSources, this.excludedSources)) return false;
        if ( ! Objects.equals(other.restrict, this.restrict)) return false;
        if ( ! Objects.equals(other.defaultIndex, this.defaultIndex)) return false;
        if ( ! Objects.equals(other.type, this.type)) return false;

        if (other.queryTree == null && this.queryTree == null) // don't cause query parsing
            return Objects.equals(other.queryString, this.queryString) &&
                   Objects.equals(other.filter, this.filter);
        else // make sure we compare a parsed variant of both
            return Objects.equals(other.getQueryTree(), this.getQueryTree());
    }

    @Override
    public int hashCode() {
        return Objects.hash(this.getClass(), encoding, filter, language, getQueryTree(),
                            sources, excludedSources, restrict, defaultIndex, type, searchGroup, searchPath);
    }

    @Override
    public Model clone() {
        try {
            Model clone = (Model)super.clone();
            if (queryTree != null)
                clone.queryTree = this.queryTree.clone();
            if (sources != null)
                clone.sources = new LinkedHashSet<>(this.sources);
            if (excludedSources != null)
                clone.excludedSources = new LinkedHashSet<>(this.excludedSources);
            if (restrict != null)
                clone.restrict = new LinkedHashSet<>(this.restrict);
            return clone;
        }
        catch (CloneNotSupportedException e) {
            throw new RuntimeException("Someone inserted a noncloneable superclass", e);
        }
    }

    public Model cloneFor(Query query)  {
        Model model = this.clone();
        model.setParent(query);
        return model;
    }

    /** Returns the query owning this, never null */
    public Query getParent() { return parent; }

    /** Assigns the query owning this */
    public void setParent(Query parent) {
        this.parent = Objects.requireNonNull(parent, "A query models parent cannot be null");
    }

    /**
     * Sets the set of sources this query will search from a comma-separated string of source names.
     * A name prefixed by '-' is instead added to the set of <i>excluded</i> sources, see {@link #getExcludedSources()}.
     * Both sets are replaced by this call.
     *
     * @throws IllegalInputException if an entry consists of '-' with no source name after it
     */
    public void setSources(String sourceString) {
        sources.clear();
        excludedSources.clear();
        for (String item : sourceString.split(",")) {
            item = item.trim();
            if (item.startsWith("-")) {
                String excluded = item.substring(1).trim();
                if (excluded.isEmpty()) {
                    throw new IllegalInputException("Invalid entry '" + item + "' in sources: " +
                                                    "'-' must be followed by a source name");
                }
                excludedSources.add(excluded);
            } else {
                sources.add(item);
            }
        }
    }

    /**
     * Returns the set of sources this query will search.
     * This set can be modified to change the set of sources. If all sources are to be searched, this returns
     * an empty set. Sources in this set which are also in {@link #getExcludedSources()} will not be searched.
     *
     * @return the set of sources to search, never null
     */
    public Set<String> getSources() { return sources; }

    /**
     * Returns the set of sources this query will <i>not</i> search, regardless of what {@link #getSources()}
     * or the YQL sources clause selects. This set can be modified to change the set of excluded sources.
     * It is populated from entries prefixed by '-' in {@link #setSources(String)}. An entry may name a cluster,
     * a source, a schema, or a schema within a cluster as 'cluster.schema'.
     * A YQL query selecting from all sources does not affect it, while a source named explicitly in YQL
     * is removed from it, as the YQL selection takes precedence.
     *
     * @return the set of sources to exclude, never null
     */
    public Set<String> getExcludedSources() { return excludedSources; }

    /**
     * Sets the set of types (document type or search definition names) this query will search from a
     * comma-separated string of type names. This is useful to narrow a search to just a subset of the types available
     * from a sources
     */
    public void setRestrict(String restrictString) {
        setFromString(restrictString, restrict);
    }

    /**
     * Returns the set of types this query will search.
     * This set can be modified to change the set of types. If all types are to be searched, this returns
     * an empty set.
     *
     * @return the set of types to search, never null
     */
    public Set<String> getRestrict() { return restrict; }

    /** Sets the execution working on this. For internal use. */
    public void setExecution(Execution execution) {
        if (execution == this.execution) return;

        // If not already coupled, bind the trace of the new execution into the existing execution trace
        if (execution.trace().traceNode().isRoot()
            && execution.trace().traceNode() != this.execution.trace().traceNode().root()) {
            this.execution.trace().traceNode().add(execution.trace().traceNode());
        }

        this.execution = execution;
    }

    /** Sets the document database this will search - a document type */
    public void setDocumentDb(String documentDbName) {
        this.documentDbName = documentDbName;
    }

    /** Returns the name of the document db this should search, or null if not set. */
    public String getDocumentDb() { return documentDbName; }

    /** Returns the Execution working on this, or a null execution if none. For internal use. */
    public Execution getExecution() { return execution; }

    private void setFromString(String string, Set<String> set) {
        set.clear();
        for (String item : string.split(","))
            set.add(item.trim());
    }

    public static Model getFrom(Query q) {
        return (Model)q.properties().get(argumentTypeName);
    }

    @Override
    public String toString() {
        return "query representation [queryTree: " + queryTree + ", filter: " + filter + "]";
    }

    /** Prepares this for binary serialization. For internal use. */
    public void prepare(Ranking ranking) {
        prepareRankFeaturesFromModel(ranking);
    }

    private void prepareRankFeaturesFromModel(Ranking ranking) {
        Item root = getQueryTree().getRoot();
        if (root != null) {
            List<Item> identified = setUniqueIDs(root);
            addLabels(identified, ranking);
            List<Item> tagged = identified.stream().filter(item -> item instanceof TaggableItem).toList();
            addConnectivityRankProperties(tagged, ranking);
            addSignificances(tagged, ranking);
            addDocumentFrequencies(tagged, ranking);
        }
    }

    /**
     * Gives unique ids, in query tree order, to the taggable items and the labeled sameElement items.
     *
     * @return the items given a unique id, in the order of their ids
     */
    private List<Item> setUniqueIDs(Item root) {
        List<Item> items = new ArrayList<>();
        collectIdentifiedItems(root, items);
        int id = 1;
        for (Item i : items) {
            if (i instanceof TaggableItem t)
                t.setUniqueID(id++);
            else if (i instanceof SameElementItem s)
                s.setUniqueID(id++);
            else
                throw unexpectedIdentifiedItem(i);
        }
        return items;
    }

    private static int uniqueIdOf(Item item) {
        if (item instanceof TaggableItem t) return t.getUniqueID();
        if (item instanceof SameElementItem s) return s.getUniqueID();
        throw unexpectedIdentifiedItem(item);
    }

    private static IllegalStateException unexpectedIdentifiedItem(Item item) {
        return new IllegalStateException("Only taggable and sameElement items are given a unique id, got " +
                                         item.getClass().getSimpleName());
    }

    private void addLabels(List<Item> candidates, Ranking ranking) {
        for (Item candidate : candidates) {
            String label = candidate.getLabel();
            if (label != null) {
                String name = "vespa.label." + label + ".id";
                ranking.getProperties().put(name, String.valueOf(uniqueIdOf(candidate)));
            }
        }
    }

    private void addConnectivityRankProperties(List<Item> connectedItems, Ranking ranking) {
        for (Item link : connectedItems) {
            TaggableItem t = (TaggableItem) link;
            Item connectedTo = t.getConnectedItem();
            if (connectedTo != null && strictContains(connectedTo, connectedItems)) {
                TaggableItem t2 = (TaggableItem) connectedTo;
                String name = "vespa.term." + t.getUniqueID() + ".connexity";
                ranking.getProperties().put(name, String.valueOf(t2.getUniqueID()));
                ranking.getProperties().put(name, String.valueOf(t.getConnectivity()));
            }
        }
    }

    private void addSignificances(List<Item> candidates, Ranking ranking) {
        for (Item  candidate : candidates) {
            TaggableItem t = (TaggableItem) candidate;
            if ( ! t.hasExplicitSignificance()) continue;
            String name = "vespa.term." + t.getUniqueID() + ".significance";
            ranking.getProperties().put(name, String.valueOf(t.getSignificance()));
        }
    }

    private void addDocumentFrequencies(List<Item> candidates, Ranking ranking) {
        for (Item  candidate : candidates) {
            TaggableItem t = (TaggableItem) candidate;
            var documentFrequency = t.getDocumentFrequency();
            if (documentFrequency.isEmpty()) continue;
            String name = "vespa.term." + t.getUniqueID() + ".docfreq";
            ranking.getProperties().put(name, String.valueOf(documentFrequency.get().frequency()));
            ranking.getProperties().put(name, String.valueOf(documentFrequency.get().count()));
        }
    }

    /**
     * Collects the items to give a unique id: the taggable items, and the labeled sameElement items, in query tree
     * order. A sameElement is not taggable, but the backend ranks it as a term of its own, so it is given a unique id
     * when it has a label, which the backend can then resolve. The terms inside it are collected too.
     * <p>
     * The items below a taggable item are not collected, except below a label wrapper, so a sameElement there would
     * not be given an id. No query puts a sameElement there: phrases and the like only hold terms.
     */
    private void collectIdentifiedItems(Item root, List<Item> terms) {
        if (root == null) return;

        if (root instanceof TaggableItem) {
            // This is tested before descending, as phrases are viewed
            // as leaf nodes in the ranking code in the backend
            terms.add(root);
            if (root instanceof LabelWrapperItem c) {
                // ... but a label wrapper is not a leaf: its child subtree is ranked as usual
                for (Iterator<Item> i = c.getItemIterator(); i.hasNext();) {
                    collectIdentifiedItems(i.next(), terms);
                }
            }
        } else if (root instanceof CompositeItem c) {
            if (root instanceof SameElementItem && root.getLabel() != null)
                terms.add(root);
            for (Iterator<Item> i = c.getItemIterator(); i.hasNext();) {
                collectIdentifiedItems(i.next(), terms);
            }
        } else {} // nop
    }

    private boolean strictContains(Object needle, Collection<?> haystack) {
        for (Object pin : haystack)
            if (pin == needle) return true;
        return false;
    }

}
