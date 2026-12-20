package io.jenkins.plugins.parameterdiscovery;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.codehaus.groovy.ast.expr.ClosureExpression;
import org.codehaus.groovy.ast.expr.ConstantExpression;
import org.codehaus.groovy.ast.expr.Expression;
import org.codehaus.groovy.ast.expr.ListExpression;
import org.codehaus.groovy.ast.expr.MapExpression;
import org.codehaus.groovy.ast.expr.MethodCallExpression;
import org.codehaus.groovy.ast.expr.TupleExpression;
import org.codehaus.groovy.ast.stmt.BlockStatement;
import org.codehaus.groovy.ast.stmt.ExpressionStatement;
import org.codehaus.groovy.ast.stmt.Statement;
import org.codehaus.groovy.control.SourceUnit;

/** A bounded, all-or-nothing reader. Uses the parser, never a compiler, shell, or script instance. */
final class ParameterReader {
    static final int MAX_BYTES = 256 * 1024;
    private static final Set<String> SECTIONS =
            Set.of("agent", "environment", "options", "tools", "stages", "post", "libraries", "parameters", "triggers");

    private ParameterReader() {}

    record Spec(String type, String name, String description, String value, boolean trim, List<String> choices) {}

    static List<Spec> read(String source) {
        require(source.length() <= MAX_BYTES);
        try {
            // Stop at AST construction. In particular, never run compilation phases or AST transformations.
            SourceUnit unit = SourceUnit.create("Jenkinsfile", source);
            unit.parse();
            unit.completePhase();
            unit.nextPhase();
            unit.convert();
            var module = unit.getAST();
            List<Statement> top = module.getStatementBlock().getStatements();
            require(top.size() == 1 && module.getMethods().isEmpty());
            MethodCallExpression pipeline = call(top.get(0));
            require("pipeline".equals(pipeline.getMethodAsString()));
            List<Spec> specs = new ArrayList<>();
            Set<String> names = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            Set<String> sections = new TreeSet<>();
            for (Statement section : block(pipeline)) {
                MethodCallExpression directive = call(section);
                String key = directive.getMethodAsString();
                require(SECTIONS.contains(key) && sections.add(key));
                if ("parameters".equals(key)) {
                    for (Statement declaration : block(directive)) {
                        Spec spec = parameter(call(declaration));
                        require(specs.size() < 100 && names.add(spec.name()));
                        specs.add(spec);
                    }
                    require(!specs.isEmpty());
                }
            }
            require(sections.contains("stages"));
            return List.copyOf(specs);
        } catch (RuntimeException | StackOverflowError ignored) {
            // Groovy diagnostics may contain fragments of the repository. Never expose them to the job page.
            throw new IllegalArgumentException("Unsupported or invalid Declarative parameters");
        }
    }

    private static void require(boolean condition) {
        if (!condition) throw new IllegalArgumentException();
    }

    private static MethodCallExpression call(Statement s) {
        if (s instanceof ExpressionStatement statement
                && statement.getExpression() instanceof MethodCallExpression c
                && c.isImplicitThis()
                && !c.isSpreadSafe()
                && !c.isSafe()
                && c.getMethodAsString() != null) {
            return c;
        }
        throw new IllegalArgumentException();
    }

    private static Expression argument(MethodCallExpression c) {
        if (c.getArguments() instanceof TupleExpression args
                && args.getExpressions().size() == 1) {
            return args.getExpression(0);
        }
        throw new IllegalArgumentException();
    }

    private static List<Statement> block(MethodCallExpression c) {
        if (argument(c) instanceof ClosureExpression closure
                && !closure.isParameterSpecified()
                && closure.getCode() instanceof BlockStatement body) return body.getStatements();
        throw new IllegalArgumentException();
    }

    private static String literal(Expression e) {
        if (e instanceof ConstantExpression value
                && value.getValue() instanceof String s
                && s.length() <= 8192
                && s.codePoints().allMatch(ParameterReader::canPersist)) return s;
        throw new IllegalArgumentException();
    }

    // The result must round-trip through Jenkins config.xml, even after Groovy unescapes literals.
    private static boolean canPersist(int code) {
        return code == 9
                || code == 10
                || code == 13
                || (code >= 0x20 && code <= 0xd7ff)
                || (code >= 0xe000 && code <= 0xfffd)
                || (code >= 0x10000 && code <= 0x10ffff);
    }

    private static boolean flag(Expression e) {
        if (e instanceof ConstantExpression value && value.getValue() instanceof Boolean b) return b;
        throw new IllegalArgumentException();
    }

    private static Spec parameter(MethodCallExpression c) {
        Map<String, Expression> args = new HashMap<>();
        if (!(argument(c) instanceof MapExpression map)) throw new IllegalArgumentException();
        for (var item : map.getMapEntryExpressions()) {
            require(args.put(literal(item.getKeyExpression()), item.getValueExpression()) == null);
        }
        String name = literal(args.remove("name"));
        require(name.matches("[A-Za-z_][A-Za-z0-9_.-]{0,127}"));
        String description = args.containsKey("description") ? literal(args.remove("description")) : "";
        String type = c.getMethodAsString();
        List<String> choices = List.of();
        boolean trim = false;
        String value;
        switch (type) {
            case "booleanParam" ->
                value = Boolean.toString(args.containsKey("defaultValue") && flag(args.remove("defaultValue")));
            case "string", "text" -> {
                value = args.containsKey("defaultValue") ? literal(args.remove("defaultValue")) : "";
                trim = args.containsKey("trim") && flag(args.remove("trim"));
            }
            case "choice" -> {
                if (!(args.remove("choices") instanceof ListExpression list)) throw new IllegalArgumentException();
                choices = list.getExpressions().stream()
                        .map(ParameterReader::literal)
                        .toList();
                require(!choices.isEmpty() && choices.size() <= 256);
                value = choices.get(0);
            }
            default -> throw new IllegalArgumentException();
        }
        require(args.isEmpty());
        return new Spec(type, name, description, value, trim, choices);
    }
}
