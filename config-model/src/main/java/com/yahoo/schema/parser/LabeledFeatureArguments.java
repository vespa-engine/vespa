// Copyright Vespa.ai. Licensed under the terms of the Apache 2.0 license. See LICENSE in the project root.
package com.yahoo.schema.parser;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The named arguments of the 'labeled' rank feature, labeled(variant, name: value, ...), as accepted by
 * LabeledBlueprint in searchlib. Used both here and in the schema language server.
 *
 * @author arnej
 */
public final class LabeledFeatureArguments {

    /** The highest N of the label.N arguments: the same as LabeledBlueprint::max_label_parts in searchlib */
    public static final int MAX_LABEL_PARTS = 4;

    public static final String FIELD = "field";
    public static final String FIELDS = "fields";
    public static final String ELEMENTS = "elements";
    public static final String LABEL = "label";
    public static final String CELL_TYPE = "celltype";

    /** The names of the arguments which give the name of a dimension, other than label.N */
    private static final Set<String> dimensionArguments = Set.of(FIELDS, ELEMENTS, LABEL);

    /** All the valid argument names, in the order they are listed to users */
    public static final List<String> NAMES = names();

    private LabeledFeatureArguments() {}

    private static List<String> names() {
        List<String> names = new ArrayList<>(List.of(FIELD, FIELDS, ELEMENTS, LABEL));
        for (int n = 1; n <= MAX_LABEL_PARTS; n++)
            names.add(labelPartName(n));
        names.add(CELL_TYPE);
        return List.copyOf(names);
    }

    /** Returns the name of argument label.N */
    public static String labelPartName(int n) {
        return LABEL + "." + n;
    }

    /** Returns whether the given argument name is label.N, where N is 1 to MAX_LABEL_PARTS */
    public static boolean isLabelPartName(String name) {
        return name.length() == 7 && name.startsWith("label.") &&
               name.charAt(6) >= '1' && name.charAt(6) < (char)('1' + MAX_LABEL_PARTS);
    }

    /** Returns whether the given argument name gives the name of a dimension of the tensor */
    public static boolean isDimensionArgument(String name) {
        return dimensionArguments.contains(name) || isLabelPartName(name);
    }

    /** Returns whether the given argument name is valid */
    public static boolean isValidName(String name) {
        return FIELD.equals(name) || CELL_TYPE.equals(name) || isDimensionArgument(name);
    }

    /** Removes the same whitespace around a name or value as the backend: space, tab, CR and LF */
    public static String trim(String s) {
        int start = 0;
        int end = s.length();
        while (start < end && isSpace(s.charAt(start))) start++;
        while (end > start && isSpace(s.charAt(end - 1))) end--;
        return s.substring(start, end);
    }

    private static boolean isSpace(char c) {
        return c == ' ' || c == '\t' || c == '\n' || c == '\r';
    }

}
