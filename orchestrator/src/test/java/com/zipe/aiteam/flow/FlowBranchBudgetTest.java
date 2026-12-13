package com.zipe.aiteam.flow;

import com.sun.source.tree.*;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreeScanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.Diagnostic;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;

/** 使用語法樹而非文字行數，跨檔案加總，避免搬移或換寫法掩蓋新增分支。 */
class FlowBranchBudgetTest {
    private static final Path FLOW = Path.of("src/main/java/com/zipe/aiteam/flow");

    private static final class Budget extends TreeScanner<Void, Void> {
        int conditions, alternatives, cases;
        final Map<String, Integer> matching = new TreeMap<>();

        @Override public Void visitIf(IfTree tree, Void ignored) {
            conditions++;
            return super.visitIf(tree, ignored);
        }

        @Override public Void visitConditionalExpression(ConditionalExpressionTree tree, Void ignored) {
            alternatives++;
            return super.visitConditionalExpression(tree, ignored);
        }

        @Override public Void visitCase(CaseTree tree, Void ignored) {
            cases++;
            return super.visitCase(tree, ignored);
        }

        @Override public Void visitMethodInvocation(MethodInvocationTree tree, Void ignored) {
            if (tree.getMethodSelect() instanceof MemberSelectTree method
                    && Set.of("contains", "startsWith", "endsWith", "matches", "equals", "equalsIgnoreCase")
                            .contains(method.getIdentifier().toString())) {
                track(method.getIdentifier(), method.getExpression());
                tree.getArguments().forEach(arg -> track(method.getIdentifier(), arg));
            }
            return super.visitMethodInvocation(tree, ignored);
        }

        private void track(CharSequence method, Tree value) {
            if (value instanceof LiteralTree literal && literal.getValue() instanceof String text && !text.isBlank())
                matching.merge(method + "(" + text + ")", 1, Integer::sum);
        }

        Set<String> added(Budget base) {
            var additions = new TreeSet<String>();
            matching.forEach((key, count) -> {
                if (count > base.matching.getOrDefault(key, 0)) additions.add(key);
            });
            return additions;
        }

        int total() { return conditions + alternatives + cases; }

        @Override public String toString() {
            return "if=" + conditions + ", ternary=" + alternatives + ", case=" + cases + ", total=" + total();
        }
    }

    private Budget scan(Path root) throws Exception {
        var compiler = ToolProvider.getSystemJavaCompiler();
        var diagnostics = new DiagnosticCollector<JavaFileObject>();
        var budget = new Budget();
        try (var files = compiler.getStandardFileManager(diagnostics, Locale.ROOT, StandardCharsets.UTF_8);
             var paths = Files.walk(root)) {
            var sources = paths.filter(p -> p.toString().endsWith(".java")).sorted().toList();
            assertThat(sources).isNotEmpty();
            var task = (JavacTask) compiler.getTask(null, files, diagnostics, List.of("-proc:none"), null,
                    files.getJavaFileObjectsFromPaths(sources));
            for (var unit : task.parse()) budget.scan(unit, null);
            assertThat(diagnostics.getDiagnostics()).noneMatch(d -> d.getKind() == Diagnostic.Kind.ERROR);
        }
        return budget;
    }

    @Test void flowBudget() throws Exception {
        Budget current = scan(FLOW);
        System.out.println("flow: " + current);
        assertThat(current.conditions).isLessThanOrEqualTo(2323);
        assertThat(current.total()).isLessThanOrEqualTo(3023);
        String basePath = System.getProperty("flow.base");
        if (basePath == null) return;
        Budget base = scan(Path.of(basePath));
        System.out.println("base: " + base);
        assertThat(current.conditions).isLessThanOrEqualTo(base.conditions);
        assertThat(current.total()).isLessThanOrEqualTo(base.total());
        assertThat(current.added(base)).as("新增字串特判，請改用結構化契約或配置").isEmpty();
    }

    @Test void detectsNewSpecialCasesEvenWhenAnotherBranchWasRemoved(@TempDir Path temp) throws Exception {
        Path file = temp.resolve("Example.java");
        Files.writeString(file, "class Example { boolean test(String s) { if (s == null) return false; return true; } }");
        Budget old = scan(temp);
        Files.writeString(file, "class Example { boolean test(String s) { return s.contains(\"build failed\"); } }");
        Budget current = scan(temp);
        assertThat(current.total()).isLessThan(old.total());
        assertThat(current.added(old)).containsExactly("contains(build failed)");
    }
}
