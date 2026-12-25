package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.runtime.AgentRuntime;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** #1014：Claude Code 寫不了 `.claude/`，允許的內容類路徑改派 Codex，行為類路徑一律禁止，並由系統事後核對。 */
class ProtectedPathFallbackTest {
    @TempDir Path tmp;
    ObjectMapper mapper = new ObjectMapper();
    AgentRuntime claude = mock(AgentRuntime.class);
    TeamDefinition.Fallback fallback = new TeamDefinition.Fallback("builder_codex", List.of(".claude/rules/**", ".claude/skills/**"));

    @BeforeEach void setup() throws Exception {
        Files.createDirectories(tmp.resolve(".git"));
        when(claude.protectedWritePaths()).thenReturn(List.of(".claude/", ".git/", ".mcp.json"));
        when(claude.isProtectedWrite(anyString())).thenCallRealMethod();
    }

    ObjectNode fullstack() throws Exception {
        return (ObjectNode) mapper.readTree(Files.readString(Path.of("teams/gradle-fullstack.json")));
    }
    TeamDefinition definition(ObjectNode json) throws Exception { return mapper.treeToValue(json, TeamDefinition.class); }

    @Test void extractsPathLikeTokensFromRequirementText() {
        assertThat(ProtectedPathFallback.mentionedPaths("把 `.claude/rules/api-endpoints.md` 第 49 行改成 admin，依據 backend/src/A.kt。"))
                .contains(".claude/rules/api-endpoints.md", "backend/src/A.kt");
    }

    @Test void exactFileMountPreparationKeepsChangesAndDropsUntouchedPlaceholders() throws Exception {
        Path untouched = tmp.resolve(".claude/rules/untouched.md");
        Path edited = tmp.resolve(".claude/skills/new/SKILL.md");
        try (var targets = ProtectedPathFallback.prepareFiles(tmp,
                List.of(".claude/rules/untouched.md", ".claude/skills/new/SKILL.md"))) {
            assertThat(untouched).isRegularFile();
            assertThat(edited).isRegularFile();
            Files.writeString(edited, "驗收說明");
        }
        assertThat(untouched).doesNotExist();
        assertThat(edited).hasContent("驗收說明");
    }

    @Test void programRulesIsOptInAndOnlyForClaudeCodePrimary() throws Exception {
        assertThat(mapper.valueToTree(fallback).has("programRules")).isFalse();
        var tree = fullstack();
        ((ObjectNode) tree.path("nodes").path("implementation").path("protectedPathFallback")).put("programRules", true);
        TeamCatalog.validate(definition(tree));
        ((ObjectNode) tree.path("roles").path("builder")).put("runtime", "opencode");
        assertThatThrownBy(() -> TeamCatalog.validate(definition(tree))).hasMessageContaining("programRules");
    }

    @Test void delegatesOnlyExplicitPlanPathsNotMentionsOrOtherReceipts() throws Exception {
        var flow = new FlowRun(TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), key -> tmp.toString()));
        var node = flow.snapshot.definition().nodes().get("implementation");
        flow.receipts.put("intake", mapper.createObjectNode().put("summary", "不要修改 .claude/rules/a.md"));
        assertThat(ProtectedPathFallback.needed(flow, node, "參考 .claude/rules/a.md", claude)).isEmpty();
        ObjectNode plan = mapper.createObjectNode();
        plan.putArray("protected_path_changes").add(".claude/rules/b.md");
        flow.receipts.put("plan", plan);
        assertThat(ProtectedPathFallback.needed(flow, node, "參考 .claude/rules/a.md", claude))
                .contains(new ProtectedPathFallback.Need(List.of(".claude/rules/b.md"), List.of()));
        assertThat(ProtectedPathFallback.partViolations(List.of(".claude/rules/b.md", ".claude/rules/a.md"),
                fallback, ProtectedPathFallback.plannedPaths(flow, node))).containsExactly(".claude/rules/a.md");
        plan.putArray("protected_path_changes");
        assertThat(ProtectedPathFallback.needed(flow, node, "改 .claude/rules/a.md", claude)).isEmpty();
    }

    @Test void rootFilePathsDelegateExactlyThatFile() throws Exception {
        when(claude.protectedWritePaths()).thenReturn(List.of(".claude/", ".npmrc", ".yarnrc.yml"));
        var original = TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), key -> tmp.toString());
        ObjectNode json = mapper.valueToTree(original.definition());
        ((ObjectNode) json.path("nodes").path("implementation").path("protectedPathFallback")).putArray("paths").add(".npmrc");
        var flow = new FlowRun(new TeamDefinition.Snapshot(original.revision() + "-root-file", definition(json),
                original.repository(), original.assets()));
        var node = flow.snapshot.definition().nodes().get("implementation");
        ObjectNode plan = mapper.createObjectNode();
        plan.putArray("protected_path_changes").add(".npmrc").add(".yarnrc.yml");
        flow.receipts.put("plan", plan);
        assertThat(ProtectedPathFallback.needed(flow, node, "", claude))
                .contains(new ProtectedPathFallback.Need(List.of(".npmrc"), List.of(".yarnrc.yml")));
        assertThat(ProtectedPathFallback.partViolations(List.of(".npmrc", "sub/.npmrc"), node.protectedPathFallback(),
                ProtectedPathFallback.plannedPaths(flow, node))).containsExactly("sub/.npmrc");
    }

    @Test void planCannotDelegateInstructionFilesEvenUnderAllowedRulesDirectory() throws Exception {
        var flow=new FlowRun(TeamCatalog.load(Path.of("teams/gradle-fullstack.json"),key->tmp.toString()));
        var node=flow.snapshot.definition().nodes().get("implementation");
        var plan=mapper.createObjectNode();
        plan.putArray("protected_path_changes").add(".claude/rules/AGENTS.md").add(".claude/rules/example.md");
        flow.receipts.put("plan",plan);
        assertThat(ProtectedPathFallback.allowedFiles(flow,node)).containsExactly(".claude/rules/example.md");
        assertThat(RulesProposal.protectedBy(flow.snapshot.definition().project().protectedPaths(),".claude/rules/AGENTS.md")).isTrue();
    }

    @Test void rejectsUnsafeOrContradictoryModificationPlans() {
        for (String path : List.of("../a.md", ".claude/rules/**", ".claude/settings.json", "/tmp/a.md", ".claude//a.md")) {
            ObjectNode plan = mapper.createObjectNode();
            plan.putArray("protected_path_changes").add(path);
            assertThat(ProtectedPathFallback.planReason(plan)).as(path).isNotNull();
        }
        ObjectNode plan = mapper.createObjectNode();
        plan.putArray("protected_path_changes").add(".claude/rules/a.md");
        plan.putArray("scenarios").addObject().putArray("unchanged_paths").add(".claude/rules/a.md");
        assertThat(ProtectedPathFallback.planReason(plan)).contains("衝突");
    }

    @Test void executableFilesInDocsCannotSkipIndependentVerification() {
        for (String path : List.of("docs/init.sql", "docs/install.sh", "docs/config.yaml", "docs/app.js", "docs/sidebars.ts"))
            assertThat(DocOnlyChanges.qualifies(List.of("docs/**"), List.of(path))).as(path).isFalse();
        assertThat(DocOnlyChanges.qualifies(List.of("docs/**"), List.of("docs/install.md"))).isTrue();
    }

    @Test void auditRejectsBehaviourFilesAndUnallowedProtectedPaths() {
        assertThat(ProtectedPathFallback.violations(List.of(".claude/rules/a.md", "docs/x.md", "src/A.kt"), fallback, claude)).isEmpty();
        assertThat(ProtectedPathFallback.violations(List.of(".claude/rules/a.md", ".claude/settings.json"), fallback, claude))
                .containsExactly(".claude/settings.json");
        assertThat(ProtectedPathFallback.violations(List.of(".claude/hooks/pre.sh", ".mcp.json", ".github/workflows/ci.yml"), fallback, claude))
                .hasSize(3);
        // 原 runtime 不可用時仍擋禁止清單。
        assertThat(ProtectedPathFallback.violations(List.of(".claude/settings.local.json"), fallback, null)).hasSize(1);
    }

    @Test void configurationIsValidatedStrictly() throws Exception {
        TeamCatalog.validate(definition(fullstack()));
        for (String bad : new String[]{".claude/**", ".claude/settings/**", ".git/**", ".claude/*/x/**", "../x/**", ".claude/rules",
                ".mcp.json", ".gitmodules", "*.rc", ".envrc", ".bashrc", ".pre-commit-config.yaml", "lefthook.yml", "..", ""}) {
            var json = fullstack();
            var fb = (ObjectNode) json.path("nodes").path("implementation").path("protectedPathFallback");
            fb.putArray("paths").add(bad);
            assertThatThrownBy(() -> TeamCatalog.validate(definition(json))).as(bad).hasMessageContaining("protectedPathFallback");
        }
        // 根目錄受保護檔案沒有目錄可寫成 /**，允許逐字列檔名。
        var rootFile = fullstack();
        ((ObjectNode) rootFile.path("nodes").path("implementation").path("protectedPathFallback")).putArray("paths")
                .add(".claude/rules/**").add(".npmrc").add("gradle/wrapper/**");
        TeamCatalog.validate(definition(rootFile));
        var sameRuntime = fullstack();
        ((ObjectNode) sameRuntime.path("nodes").path("implementation").path("protectedPathFallback")).put("role", "architect");
        assertThatThrownBy(() -> TeamCatalog.validate(definition(sameRuntime))).hasMessageContaining("不同 runtime");
        var missing = fullstack();
        ((ObjectNode) missing.path("nodes").path("implementation").path("protectedPathFallback")).put("role", "nobody");
        assertThatThrownBy(() -> TeamCatalog.validate(definition(missing))).hasMessageContaining("不存在");
        var wrongNode = fullstack();
        ((ObjectNode) wrongNode.path("nodes").path("verification")).set("protectedPathFallback",
                wrongNode.path("nodes").path("implementation").path("protectedPathFallback").deepCopy());
        assertThatThrownBy(() -> TeamCatalog.validate(definition(wrongNode))).hasMessageContaining("只能設在實作節點");
    }

    @Test void delegatedInputOnlyChangesForRelevantContractsOrIssues() throws Exception {
        var flow = new FlowRun(TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), key -> tmp.toString()));
        var node = flow.snapshot.definition().nodes().get("implementation");
        flow.baselineRevision = "baseline";
        var plan = mapper.createObjectNode();
        plan.putArray("protected_path_changes").add(".claude/rules/a.md");
        var scenarios = plan.putArray("scenarios");
        scenarios.addObject().put("steps", "核對 .claude/rules/a.md");
        var unrelated = scenarios.addObject().put("steps", "核對 docs/guide.md");
        flow.receipts.put("plan", plan);
        String original = ProtectedPathFallback.inputDigest(flow, node);
        unrelated.put("steps", "核對 docs/guide.md 與 postman/api.json");
        assertThat(ProtectedPathFallback.inputDigest(flow, node)).isEqualTo(original);
        flow.issueInventory.put("I1", mapper.readTree("{\"scope\":\"REPAIR\",\"description\":\"修正 docs/guide.md\",\"evidence\":\"數值不同\"}"));
        assertThat(ProtectedPathFallback.inputDigest(flow, node)).isEqualTo(original);
        flow.issueInventory.put("I2", mapper.readTree("{\"scope\":\"REPAIR\",\"description\":\"修正文案\",\"evidence\":\"沒有明確路徑\"}"));
        assertThat(ProtectedPathFallback.inputDigest(flow, node)).isNotEqualTo(original);
        flow.issueInventory.remove("I2");
        ((ObjectNode) scenarios.get(0)).put("steps", "重新核對 .claude/rules/a.md 的新內容");
        assertThat(ProtectedPathFallback.inputDigest(flow, node)).isNotEqualTo(original);
    }

    @Test void reassignedImplementerIsToldItsBoundaries() {
        assertThat(ProtectedPathFallback.notice(fallback)).contains(".claude/rules/**", ".claude/settings", "不要嘗試 commit");
    }
}
