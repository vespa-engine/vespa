package ai.vespa.schemals.schemadocument.resolvers.RankExpression;

import java.util.ArrayList;
import java.util.List;

import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;

import ai.vespa.schemals.common.SchemaDiagnostic;
import ai.vespa.schemals.context.ParseContext;
import ai.vespa.schemals.tree.rankingexpression.RankNode;

/**
 * The 'labeled' rank feature. A bare 'labeled' (without parentheses) may be a constant or an input,
 * so only 'labeled()', with no arguments, is reported as missing the variant.
 */
public class LabeledFunction extends GenericFunction {

    public LabeledFunction() {
        super("labeled", new LabeledFunctionSignature());
    }

    @Override
    public List<Diagnostic> handleArgumentList(ParseContext context, RankNode node, boolean ignoreProperty) {
        List<Diagnostic> diagnostics = new ArrayList<>(super.handleArgumentList(context, node, ignoreProperty));
        if (node.getArgumentListExists() && node.getChildren().isEmpty()) {
            diagnostics.add(new SchemaDiagnostic.Builder()
                .setRange(node.getRange())
                .setMessage("The first argument must be the variant, 'bm25' or 'item'.")
                .setSeverity(DiagnosticSeverity.Error)
                .build());
        }
        return diagnostics;
    }
}
