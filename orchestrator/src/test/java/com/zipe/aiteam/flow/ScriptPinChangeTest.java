package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.task.Task;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.stream.Stream;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** #1071：被釘選的驗收腳本改版時，停下請負責人核准，核准只改這一個釘選值。 */
class ScriptPinChangeTest {
    static final String OLD = "a".repeat(64), NEW = "b".repeat(64);
    final ObjectMapper mapper = new ObjectMapper();
    @TempDir Path tmp;

    @Test void onlyMatchingSuccessorInheritsAndReapprovalKeepsOriginalSharedHash() throws Exception {
        var parent = flow();
        var original = parent.snapshot;
        assertThat(mapper.writeValueAsString(parent)).doesNotContain("taskPins");
        var hash = ScriptPinChange.sha256("v2");
        ScriptPinChange.apply(parent, new ScriptPinChange.Pending("pinned-check", "qa/check.sh", OLD, NEW, "a"));
        ScriptPinChange.apply(parent, new ScriptPinChange.Pending("pinned-check", "qa/check.sh", NEW, hash, "b"));
        var pin = parent.taskPins.get("pinned-check");
        assertThat(pin.expected()).isEqualTo(OLD);
        var ws = mock(WorkspaceManager.class);
        when(ws.headSha("child")).thenReturn("c");
        when(ws.clean("child")).thenReturn(true);
        when(ws.readCommittedText("child", "c", "qa/check.sh", 1_048_576)).thenReturn("changed", "v2");
        var child = new FlowRun(original);
        parent.origin = child.origin = "repo";
        assertThat(ScriptPinChange.inherit(parent, child, ws, "child", pin)).contains("未沿用");
        assertThat(child.taskPins).isEmpty();
        assertThat(child.snapshot).isSameAs(original);
        assertThat(ScriptPinChange.inherit(parent, child, ws, "child", pin)).contains("沿用已核對");
        assertThat(child.taskPins).containsEntry("pinned-check", pin);
        assertThat(child.snapshot.definition().project().operations().get("pinned-check").scriptSha256()).isEqualTo(hash);
        assertThat(child.planApprovals).isEmpty();
        assertThat(original.definition().project().operations().get("pinned-check").scriptSha256()).isEqualTo(OLD);
        assertThatThrownBy(() -> ScriptPinChange.requireScope(parent, child.snapshot, pin)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void promotionRequiresMergedApprovedHeadAndFreshMatchingBase() throws Exception {
        var f = flow();
        Path file = tmp.resolve("teams-a/node-web.json");
        Path overlay = Files.createDirectories(tmp.resolve("team-overlay"));
        Files.copy(file, overlay.resolve("node-web.json"));
        var env = new org.springframework.mock.env.MockEnvironment()
                .withProperty("AI_TEAM_DEFINITION", file.toString()).withProperty("AI_TEAM_HOME", tmp.toString())
                .withProperty("AI_TEAM_NODE_REPO", tmp.resolve("repo").toString());
        var catalog = new TeamCatalog(env);
        var hash = ScriptPinChange.sha256("approved");
        ScriptPinChange.apply(f, new ScriptPinChange.Pending("pinned-check", "qa/check.sh", OLD, hash, "a"));
        f.approvalHead = f.publishedHead = "b";
        f.branch = "feature/task";
        f.origin = "repo";
        var ws = mock(WorkspaceManager.class);
        var repo = Path.of(f.snapshot.repository());
        when(ws.repositoryOrigin(repo)).thenReturn("repo");
        when(ws.fetchBaseHead(repo, "main")).thenReturn("base");
        when(ws.readCommittedText("task", "b", "qa/check.sh", 1_048_576)).thenReturn("approved");
        when(ws.readCommittedText(repo, "base", "qa/check.sh", 1_048_576)).thenReturn("other", "approved");
        var merged = new com.zipe.aiteam.publish.PullRequestPublisher.PullRequestState(1, "closed", true, null, null, f.branch, "b", "main");
        var closed = new com.zipe.aiteam.publish.PullRequestPublisher.PullRequestState(1, "closed", false, null, null, f.branch, "b", "main");
        assertThatThrownBy(() -> PinnedConfigUpdater.promote(catalog, ws, tmp, f, closed, "task")).hasMessageContaining("合併版本");
        f.publishedHead = "other";
        assertThatThrownBy(() -> PinnedConfigUpdater.promote(catalog, ws, tmp, f, merged, "task")).hasMessageContaining("合併版本");
        f.publishedHead = "b";
        assertThatThrownBy(() -> PinnedConfigUpdater.promote(catalog, ws, tmp, f, merged, "task")).hasMessageContaining("基準腳本不符");
        assertThat(Files.readString(file)).contains(OLD);
        assertThat(PinnedConfigUpdater.promote(catalog, ws, tmp, f, merged, "task")).contains("已更新共用腳本");
        assertThat(catalog.snapshot().revision()).isEqualTo(f.snapshot.revision());
        assertThat(Files.readString(overlay.resolve("node-web.json"))).contains(hash);
    }

    /** 複製內附 teams，在 node-web 加一個釘選 bash 腳本操作，回傳配置檔路徑。 */
    Path teamsWithPin(String sha) throws Exception {
        Path teams = tmp.resolve("teams-" + sha.charAt(0));
        try (Stream<Path> walk = Files.walk(Path.of("teams"))) {
            for (Path source : walk.toList()) {
                Path target = teams.resolve(Path.of("teams").relativize(source).toString());
                if (Files.isDirectory(source)) Files.createDirectories(target); else Files.copy(source, target);
            }
        }
        Path file = teams.resolve("node-web.json");
        ObjectNode tree = (ObjectNode) mapper.readTree(Files.readString(file));
        ObjectNode project = (ObjectNode) tree.path("project");
        project.withArray("requiredTools").add("bash");
        ((ObjectNode) project.path("operations")).set("pinned-check", mapper.readTree("""
                {"nodes":["verification"],"directory":".","argv":["bash","qa/check.sh"],"writes":[],"scriptSha256":"%s"}
                """.formatted(sha)));
        Files.writeString(file, mapper.writerWithDefaultPrettyPrinter().writeValueAsString(tree));
        return file;
    }

    FlowRun flow() throws Exception {
        Files.createDirectories(tmp.resolve("repo/.git"));
        return new FlowRun(TeamCatalog.load(teamsWithPin(OLD), key -> tmp.resolve("repo").toString()));
    }

    @Test void patchedSnapshotHasTheSameRevisionAsReloadingTheUpdatedFile() throws Exception {
        FlowRun flow = flow();
        // 同一個配置檔改成新值後重新載入（${teams} 會展開成所在目錄，所以要在同一個目錄）。
        Path file = tmp.resolve("teams-a").resolve("node-web.json");
        Files.writeString(file, Files.readString(file).replace(OLD, NEW));
        var reloaded = TeamCatalog.load(file, key -> tmp.resolve("repo").toString());
        var patched = TeamCatalog.withScriptPin(flow.snapshot.definition(), "pinned-check", NEW);
        assertThat(TeamCatalog.revision(flow.snapshot.definition(), flow.snapshot.repository(), flow.snapshot.assets()))
                .isEqualTo(flow.snapshot.revision());
        assertThat(TeamCatalog.revision(patched, flow.snapshot.repository(), flow.snapshot.assets()))
                .isEqualTo(reloaded.revision());
    }

    @Test void approvalChangesOnlyThePinKeepsPlanApprovalAndInvalidatesVerification() throws Exception {
        FlowRun flow = flow();
        var before = flow.snapshot;
        flow.planApprovals.put("plan", new PlanApproval("plan", "digest", "baseline", before.revision(), "owner", "t"));
        flow.receipts.put("verification", mapper.createObjectNode());
        flow.receipts.put("implementation", mapper.createObjectNode());
        var pending = new ScriptPinChange.Pending("pinned-check", "qa/check.sh", OLD, NEW, "head");
        flow.pendingScriptPin = pending;

        ScriptPinChange.apply(flow, pending);

        assertThat(flow.snapshot.definition().project().operations().get("pinned-check").scriptSha256()).isEqualTo(NEW);
        ObjectNode a = mapper.valueToTree(before.definition()), b = mapper.valueToTree(flow.snapshot.definition());
        ((ObjectNode) a.path("project").path("operations").path("pinned-check")).remove("scriptSha256");
        ((ObjectNode) b.path("project").path("operations").path("pinned-check")).remove("scriptSha256");
        assertThat(b).isEqualTo(a);
        assertThat(flow.migrationHistory).containsExactly(before);
        assertThat(flow.planApprovals.get("plan").configuration()).isEqualTo(flow.snapshot.revision());
        assertThat(flow.receipts).containsKey("implementation").doesNotContainKey("verification");
        assertThat(flow.pendingScriptPin).isNull();
        assertThatThrownBy(() -> ScriptPinChange.apply(flow, pending)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void committedMismatchReportsOnlyAScriptWhoseCommittedContentDiffers() throws Exception {
        FlowRun flow = flow();
        var workspaces = mock(WorkspaceManager.class);
        when(workspaces.readCommittedText("42", "h", "qa/check.sh", 1_048_576)).thenReturn("echo new\n");
        var pending = ScriptPinChange.committedMismatch(flow.snapshot.definition(), "verification", workspaces, "42", "h");
        assertThat(pending).isEqualTo(new ScriptPinChange.Pending("pinned-check", "qa/check.sh", OLD,
                ScriptPinChange.sha256("echo new\n"), "h"));
        assertThat(ScriptPinChange.committedMismatch(flow.snapshot.definition(), "review", workspaces, "42", "h")).isNull();
        when(workspaces.readCommittedText("42", "h", "qa/check.sh", 1_048_576))
                .thenThrow(new WorkspaceManager.WorkspaceException("missing"));
        assertThat(ScriptPinChange.committedMismatch(flow.snapshot.definition(), "verification", workspaces, "42", "h")).isNull();
    }

    @Test void pendingPinOffersApprovalAndNoOptionThatWouldStopAgainForTheSameReason() throws Exception {
        FlowRun flow = flow();
        Task task = new Task("42", "c", "t", "u", "改驗收腳本");
        task.state(Task.State.AWAIT_HUMAN);
        flow.pendingScriptPin = new ScriptPinChange.Pending("pinned-check", "qa/check.sh", OLD, NEW, "h".repeat(40));
        var options = HumanOptions.options(task, flow, true, true, null);
        assertThat(options).extracting(HumanOptions.Option::kind).containsExactly(
                HumanOptions.SCRIPT_PIN, HumanOptions.SCRIPT_PIN_DIFF, HumanOptions.SUPPLEMENT, HumanOptions.REPORT);
        assertThat(options.getFirst().command()).isEqualTo("核准驗收腳本 pinned-check " + NEW + " " + "h".repeat(40));
        assertThat(options).noneMatch(o -> o.kind().equals(HumanOptions.RESUME) || o.kind().equals(HumanOptions.SUCCESSOR));
    }

    @Test void noticeIsPlainAndAgentsAreToldTheOwnerApprovesTheNewVersion() throws Exception {
        FlowRun flow = flow();
        var pending = new ScriptPinChange.Pending("pinned-check", "qa/check.sh", OLD, NEW, "cdec8e5aaaa");
        String diff = "--- a/qa/check.sh\n+++ b/qa/check.sh\n@@ -1 +1,2 @@\n-old\n+new\n+more\n";
        assertThat(ScriptPinChange.notice(pending, diff)).contains("qa/check.sh").contains("+2／−1 行（從任務起點到 commit cdec8e5）")
                .contains("核准新版驗收腳本").doesNotContain("Exception").doesNotContain("SHA-256");
        assertThat(ScriptPinChange.diffMessage(pending, diff)).contains("```").contains("+more");
        var nodes = flow.snapshot.definition().nodes();
        assertThat(ScriptPinChange.agentNotice(flow.snapshot.definition(), nodes.get("plan"))).contains("qa/check.sh").contains("負責人核准")
                .contains("AI_TEAM_EVIDENCE").contains("輔助檔");
        assertThat(ScriptPinChange.agentNotice(flow.snapshot.definition(), nodes.get("review"))).isEmpty();
    }
}
