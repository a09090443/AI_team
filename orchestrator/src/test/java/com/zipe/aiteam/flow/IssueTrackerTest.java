package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.*;
import static org.assertj.core.api.Assertions.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

class IssueTrackerTest {
    @TempDir Path tmp;
    ObjectMapper json = new ObjectMapper();
    FlowRun flow;
    @BeforeEach void setup() throws Exception {
        Files.createDirectories(tmp.resolve(".git"));
        flow = new FlowRun(TeamCatalog.load(Path.of("teams/node-web.json"), k -> tmp.toString()));
    }
    ObjectNode report() {
        ObjectNode r = json.createObjectNode().put("issue_revision", IssueTracker.revision(flow));
        r.putArray("issue_updates"); r.putArray("issue_checks");
        return r;
    }
    ObjectNode issue(String id, String scope) {
        ObjectNode i = json.createObjectNode().put("id", id).put("description", "Problem " + id)
                .put("evidence", "file:12 mismatch").put("scope", scope).put("reason", "Requested target");
        i.putArray("requirement_ids").add("R1"); return i;
    }
    Node node(Gate gate) { return flow.snapshot.definition().nodes().values().stream().filter(n -> n.gate() == gate).findFirst().orElseThrow(); }
    void discover(int count) {
        ObjectNode r = report(); for (int i=1; i<=count; i++) r.withArray("issue_updates").add(issue("I" + i, "REPAIR"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REQUIREMENTS), r, "42")).isNull();
    }
    ObjectNode intake(String intent, String route) {
        ObjectNode r = report().put("work_intent", intent).put("intent_evidence", "Please check and fix").put("route", route);
        r.putArray("requirements").addObject().put("id", "R1");
        flow.issueInventory.values().forEach(i -> r.withArray("issue_updates").add(i.deepCopy()));
        return r;
    }
    ObjectNode checks(int count) {
        ObjectNode r = report(); for(int i=1;i<=count;i++) r.withArray("issue_checks").addObject()
                .put("id", "I" + i).put("status", "PASS").put("evidence", "Independent verification file:12 / operation log");
        return r;
    }
    @Test void nineFindingsCannotCloseWithOneCheckOrImplementationClaim() {
        discover(9);
        assertThat(IssueTracker.reportReason(node(Gate.REQUIREMENTS), intake("WORK", "question"), flow)).contains("純問答");
        assertThat(IssueTracker.checksReason(checks(1), flow)).contains("I9", "I2");
        flow.receipts.put("implementation", checks(9));
        assertThat(IssueTracker.completionReason(flow)).isNotNull();
        flow.receipts.put("verification", checks(9));
        assertThat(IssueTracker.completionReason(flow)).isNull();
    }
    /** #1040／#1042：改寫既有 description 是格式錯誤，給出原文讓同一個 agent 修正；原則類錯誤不給。 */
    @Test void formatErrorsGetCorrectionWithStoredTextButPolicyErrorsDoNot() {
        discover(1);
        ObjectNode changed = report(); changed.withArray("issue_updates").add(issue("I1", "REPAIR").put("description", "Problem I1；負責人已決定接受"));
        String reason = IssueTracker.ingest(flow, node(Gate.VERIFICATION), changed, "42");
        assertThat(reason).isEqualTo(IssueTracker.DESCRIPTION_CHANGED + "I1");
        assertThat(IssueTracker.formatCorrection(flow, reason)).contains("不計重跑次數").contains("逐字為：\nProblem I1").contains("evidence／reason");

        ObjectNode stale = report().put("issue_revision", "old");
        String staleReason = IssueTracker.ingest(flow, node(Gate.VERIFICATION), stale, "42");
        assertThat(IssueTracker.formatCorrection(flow, staleReason)).contains("issue_revision=" + IssueTracker.revision(flow));

        ObjectNode downgrade = report(); downgrade.withArray("issue_updates").add(issue("I1", "EXCLUDED"));
        String policy = IssueTracker.ingest(flow, node(Gate.VERIFICATION), downgrade, "42");
        assertThat(policy).contains("降為");
        assertThat(IssueTracker.formatCorrection(flow, policy)).isNull();
        assertThat(IssueTracker.formatCorrection(flow, IssueTracker.DESCRIPTION_CHANGED + "UNKNOWN")).isNull();
        assertThat(IssueTracker.formatCorrection(flow, null)).isNull();
    }
    /** #1011：下游替既有問題多掛基準沒有的需求 ID，請同一個 agent 照原對應重送；需求階段仍可改對應。 */
    @Test void changedRequirementMappingGetsCorrectionWithStoredIds() {
        discover(1);
        ObjectNode remapped = report(); remapped.withArray("issue_updates").add(issue("I1", "REPAIR"));
        ((ArrayNode) remapped.withArray("issue_updates").get(0).get("requirement_ids")).add("REQ-FIX-1");
        String reason = IssueTracker.ingest(flow, node(Gate.REPORT), remapped, "42");
        assertThat(reason).isEqualTo(IssueTracker.MAPPING_CHANGED + "I1");
        assertThat(flow.issueInventory.get("I1").path("requirement_ids").toString()).isEqualTo("[\"R1\"]");
        assertThat(IssueTracker.formatCorrection(flow, reason)).contains("不計重跑次數").contains("維持為：[\"R1\"]").contains("不要新增需求 ID");
        assertThat(IssueTracker.formatCorrection(flow, IssueTracker.MAPPING_CHANGED + "UNKNOWN")).isNull();
        assertThat(IssueTracker.ingest(flow, node(Gate.REQUIREMENTS), remapped, "42")).isNull();
    }
    /** #1012：服務節點登記的問題要部署後才能確認；驗收可留 OPEN 交開發後部署，其餘問題與審查照樣要求 PASS。 */
    @Test void serviceIssueOpenAtVerificationIsDeferredToPostDevelopmentDeploy() {
        flow.node = "service";
        ObjectNode found = report(); found.withArray("issue_updates").add(issue("I1", "REPAIR"));
        assertThat(IssueTracker.ingest(flow, node(Gate.SERVICE), found, "42")).isNull();
        flow.node = "verification";
        found = report(); found.withArray("issue_updates").add(issue("I2", "REPAIR"));
        assertThat(IssueTracker.ingest(flow, node(Gate.VERIFICATION), found, "42")).isNull();

        ObjectNode r = checks(2); ((ObjectNode) r.withArray("issue_checks").get(0)).put("status", "OPEN");
        Node verification = flow.snapshot.definition().nodes().get("verification");
        assertThat(IssueTracker.reportReason(verification, r, flow)).isNull();
        assertThat(IssueTracker.deferredDeploy(flow, verification, r)).isEqualTo("deploy");
        assertThat(IssueTracker.reportReason(node(Gate.REVIEW), r, flow)).contains("I1");
        assertThat(IssueTracker.reportReason(flow.snapshot.definition().nodes().get("deploy"), r, flow)).contains("I1");

        ObjectNode codeOpen = checks(2); ((ObjectNode) codeOpen.withArray("issue_checks").get(1)).put("status", "OPEN");
        assertThat(IssueTracker.reportReason(verification, codeOpen, flow)).contains("I2");
        assertThat(IssueTracker.deferredDeploy(flow, verification, checks(2))).isNull();
    }
    @Test void reviewIssueOpenAtVerificationIsAlsoDeferredToDeploy() {
        // #1012：審查登記「交付網址連線失敗」，驗收無從確認，又不能交部署，就在驗收與分流之間來回到上限。
        flow.node = "review";
        ObjectNode found = report(); found.withArray("issue_updates").add(issue("I1", "REPAIR"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REVIEW), found, "42")).isNull();
        ObjectNode r = checks(1); ((ObjectNode) r.withArray("issue_checks").get(0)).put("status", "OPEN");
        Node verification = flow.snapshot.definition().nodes().get("verification");
        assertThat(IssueTracker.reportReason(verification, r, flow)).isNull();
        assertThat(IssueTracker.deferredDeploy(flow, verification, r)).isEqualTo("deploy");
        assertThat(IssueTracker.reportReason(node(Gate.REVIEW), r, flow)).contains("I1");
        // 部署回 RUNNING 時同樣可留 OPEN 等系統交付實測；服務沒在跑就照舊擋下。
        Node deploy = flow.snapshot.definition().nodes().get("deploy");
        assertThat(IssueTracker.reportReason(deploy, r, flow)).contains("I1");
        assertThat(IssueTracker.reportReason(deploy, r.deepCopy().put("service_status", "RUNNING"), flow)).isNull();
    }
    @Test void intakeIssueOnlyDefersWithMatchingApprovedPlanAndDeploymentHealthEvidence() throws Exception {
        assertPlannedDeployment("intake");
    }

    @Test void triageIssueOnlyDefersWithMatchingApprovedPlanAndDeploymentHealthEvidence() throws Exception {
        assertPlannedDeployment("triage");
    }

    private void assertPlannedDeployment(String origin) throws Exception {
        ObjectNode definition = json.valueToTree(flow.snapshot.definition());
        ((ObjectNode) definition.path("project")).putObject("autonomy").put("deferUnverifiable", true);
        ((ObjectNode) definition.path("project")).putObject("serviceTarget").put("name", "test-host")
                .putObject("checks").put("start", "service-start").put("health", "service-health");
        flow.snapshot = new Snapshot("deployment", json.treeToValue(definition, TeamDefinition.class),
                flow.snapshot.repository(), flow.snapshot.assets());
        flow.node = origin;
        ObjectNode found = report();
        found.withArray("issue_updates").add(issue("I1", "REPAIR"));
        assertThat(IssueTracker.ingest(flow, flow.snapshot.definition().nodes().get(origin), found, "42")).isNull();
        flow.receipts.put("intake", json.readTree("""
                {"requirements":[{"id":"R1","acceptance_items":[{"id":"A-code"},{"id":"A-http"}]}]}
                """));
        flow.baselineRevision = Traceability.digest(flow.receipts.get("intake"));
        flow.acceptanceOwner = "owner";
        flow.receipts.put("plan", json.readTree("""
                {"scenarios":[{"acceptance_ids":["A-code"]}],
                 "deferred_acceptance":[{"acceptance_id":"A-http","reason":"No deployed server in QA","needs":"Sandbox HTTP"}]}
                """));
        Node verification = flow.snapshot.definition().nodes().get("verification");
        Node deploy = flow.snapshot.definition().nodes().get("deploy");
        ObjectNode qa = checks(1);
        ((ObjectNode) qa.path("issue_checks").get(0)).put("status", "OPEN");
        assertThat(IssueTracker.reportReason(verification, qa, flow)).contains("I1");
        flow.planApprovals.put("plan", PlanApproval.approve(flow, "plan",
                Traceability.digest(flow.receipts.get("plan")), "owner"));
        assertThat(IssueTracker.reportReason(verification, qa, flow)).isNull();
        assertThat(IssueTracker.deferredDeploy(flow, verification, qa)).isEqualTo("deploy");
        assertThat(IssueTracker.reportReason(node(Gate.REVIEW), qa, flow)).contains("I1");
        if ("triage".equals(origin)) {
            ObjectNode changed = definition.deepCopy();
            ((ObjectNode) changed.path("nodes").path("triage").path("routes")).remove("service");
            var original = flow.snapshot;
            flow.snapshot = new Snapshot(original.revision(), json.treeToValue(changed, TeamDefinition.class),
                    original.repository(), original.assets());
            assertThat(IssueTracker.deferredDeploy(flow, verification, qa)).isNull();
            flow.snapshot = original;
        }
        flow.receipts.put("verification", qa);
        assertThat(IssueTracker.completionReason(flow)).isNotNull();
        assertThat(IssueTracker.reportReason(deploy, qa.deepCopy().put("service_status", "RUNNING"), flow)).contains("I1");
        ObjectNode deployment = (ObjectNode) json.readTree("""
                {"target":"test-host","service_status":"RUNNING","product_code_changed":false,"uncertainties":[],
                 "checks":[{"name":"start","operation_id":"service-start","status":"PASS","exit_code":0,"evidence":"start log","acceptance_ids":["A-http"]},
                           {"name":"health","operation_id":"service-health","status":"PASS","exit_code":0,"evidence":"HTTP log","acceptance_ids":["A-code"]}]}
                """);
        assertThat(ServiceDelivery.blockingReason(deployment, flow, deploy)).contains("health", "A-http");
        ((ObjectNode) deployment.path("checks").get(1)).putArray("acceptance_ids").add("A-http");
        assertThat(ServiceDelivery.blockingReason(deployment, flow, deploy)).isNull();
        ((ArrayNode) flow.issueInventory.get("I1").path("requirement_ids")).set(0, TextNode.valueOf("unrelated"));
        qa.put("issue_revision", IssueTracker.revision(flow));
        assertThat(IssueTracker.deferredDeploy(flow, verification, qa)).isNull();
    }
    @Test void noSilentDeletionOrScopeDowngradeOrIdReuse() {
        discover(2);
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),report(),"42")).isNull();
        assertThat(flow.issueInventory).hasSize(2);
        ObjectNode r=report();r.withArray("issue_updates").add(issue("I1","EXCLUDED"));
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),r,"42")).contains("降為");
        r=report(); r.withArray("issue_updates").add(issue("I1","REPAIR").put("description","different"));
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),r,"42")).contains("覆寫");
        assertThat(flow.issueInventory.get("I1").path("scope").asText()).isEqualTo("REPAIR");
    }
    @Test void mappingAndFullIntakeInventoryAreMandatory() {
        discover(2);ObjectNode r=intake("WORK","implementation");
        ((ArrayNode)r.path("issue_updates")).remove(1);
        assertThat(IssueTracker.reportReason(node(Gate.REQUIREMENTS),r,flow)).contains("遺漏");
        r=intake("WORK","implementation");r.putArray("requirements");
        assertThat(IssueTracker.reportReason(node(Gate.REQUIREMENTS),r,flow)).contains("不存在");
    }
    @Test void explicitReadOnlyRemainsReadOnlyAndFindingsRemainVisible() {
        ObjectNode r=report();r.withArray("issue_updates").add(issue("I1","OBSERVATION"));
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),r,"42")).isNull();
        assertThat(IssueTracker.reportReason(node(Gate.REQUIREMENTS),intake("READ_ONLY","question"),flow)).isNull();
        assertThat(IssueTracker.reportReason(node(Gate.REQUIREMENTS),intake("READ_ONLY","implementation"),flow)).contains("唯讀");
        assertThat(IssueTracker.reportReason(node(Gate.REQUIREMENTS),intake("WORK","question"),flow)).contains("觀察");
    }
    @Test void continuationPersistsAllIssuesAndEvidenceButRequiresNewVerification() throws Exception {
        discover(9); ObjectNode verified=checks(9);flow.receipts.put("verification",verified);
        IssueTracker.rememberEvidence(flow,node(Gate.VERIFICATION),verified,"abc");
        FlowRun child=new FlowRun(flow.snapshot);IssueTracker.inherit(flow,child);
        FlowRun restored=json.readValue(json.writeValueAsString(child),FlowRun.class);
        assertThat(restored.issueInventory).hasSize(9);assertThat(restored.issueEvidence).hasSize(9);
        assertThat(restored.issueInventory.get("I9").path("source_task").asText()).isEqualTo("42");
        assertThat(IssueTracker.completionReason(restored)).isNotNull();
        child.issueInventory.clear();assertThat(flow.issueInventory).hasSize(9);
    }
    @Test void laterDiscoveryInvalidatesPreviousVerification() {
        discover(1);ObjectNode previous=checks(1);flow.receipts.put("verification",previous);
        ObjectNode r=report();r.withArray("issue_updates").add(issue("I2","REPAIR"));
        assertThat(IssueTracker.ingest(flow,node(Gate.REVIEW),r,"42")).isNull();
        assertThat(IssueTracker.checksReason(previous,flow)).contains("變更");
        assertThat(IssueTracker.completionReason(flow)).isNotNull();
    }
    @Test void laterReadOnlyObservationsKeepPreviousVerificationButActionableChangesDoNot() {
        // #1044：QA 全部 PASS 後，審查把 LOW 提醒記成 OBSERVATION，發布閘門卻判定「仍有未驗證項目」。
        discover(2); ObjectNode previous = checks(2); flow.receipts.put("verification", previous);
        ObjectNode r = report(); r.withArray("issue_updates").add(issue("O1", "OBSERVATION")).add(issue("O2", "OBSERVATION"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REVIEW), r, "42")).isNull();
        assertThat(IssueTracker.checksReason(previous, flow)).isNull();
        assertThat(IssueTracker.completionReason(flow)).isNull();
        assertThat(IssueTracker.summary(flow)).contains("本輪已驗證 2 項", "待處理 0 項");
        // 之後只要新增需要處理的項目，舊核對就失效；尾端是觀察也不能蓋掉中間的 REPAIR。
        r = report(); r.withArray("issue_updates").add(issue("I3", "REPAIR"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REVIEW), r, "42")).isNull();
        r = report(); r.withArray("issue_updates").add(issue("O3", "OBSERVATION"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REVIEW), r, "42")).isNull();
        assertThat(IssueTracker.checksReason(previous, flow)).contains("變更");
        assertThat(IssueTracker.completionReason(flow)).isNotNull();
        assertThat(IssueTracker.checkedRevisionStillValid(flow, "")).isFalse();
    }
    @Test void duplicateUnknownAndOpenChecksRejected() {
        discover(1); ObjectNode r=checks(1);r.withArray("issue_checks").add(r.path("issue_checks").get(0));
        assertThat(IssueTracker.checksReason(r,flow)).contains("無效");
        r=checks(2);assertThat(IssueTracker.checksReason(r,flow)).contains("無效");
        r=checks(1);((ObjectNode)r.path("issue_checks").get(0)).put("status","OPEN");
        assertThat(IssueTracker.checksReason(r,flow)).contains("尚未解決");
    }
    @Test void decisionCannotBeSelfApprovedByPassingCheck() {
        ObjectNode r=report();r.withArray("issue_updates").add(issue("I1","DECISION"));
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),r,"42")).isNull();
        assertThat(IssueTracker.checksReason(checks(1),flow)).contains("必要決策");
    }
    /** #1055：驗收時只差待決項目，負責人事後裁定排除；同一份驗收仍有效，其他待處理項目一有變動就失效。 */
    @Test void ownerDecisionKeepsTheCheckedVerificationValidButOtherChangesDoNot() {
        ObjectNode r = report(); r.withArray("issue_updates").add(issue("I1", "REPAIR")).add(issue("I2", "DECISION"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REQUIREMENTS), r, "42")).isNull();
        ObjectNode verified = checks(2); ((ObjectNode) verified.path("issue_checks").get(1)).put("status", "OPEN");
        assertThat(IssueTracker.checksReason(verified, flow)).contains("I2");

        IssueTracker.resolveByOwner(flow, "I2", "owner", "2026-10-23T09:50:49Z");
        assertThat(flow.issueInventory.get("I2").path("scope").asText()).isEqualTo("EXCLUDED");
        assertThat(flow.issueInventory.get("I2").path("description").asText()).isEqualTo("Problem I2");
        assertThat(flow.issueEvidence.get(IssueTracker.OWNER_DECISION + "I2").path("previous").path("scope").asText()).isEqualTo("DECISION");
        assertThat(IssueTracker.checksReason(verified, flow)).isNull();
        assertThatThrownBy(() -> IssueTracker.resolveByOwner(flow, "I1", "owner", "now")).hasMessageContaining("不是待決");

        r = report(); r.withArray("issue_updates").add(issue("I3", "REPAIR"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REVIEW), r, "42")).isNull();
        assertThat(IssueTracker.checksReason(verified, flow)).contains("變更");
    }
    /** 只更新既有項目的說明不改變驗收對象，舊驗收仍有效（#1012 起含待修項目）；改範圍或新增項目就失效。 */
    @Test void notesKeepVerificationButScopeChangesAndNewItemsDoNot() {
        ObjectNode r = report(); r.withArray("issue_updates").add(issue("I1", "REPAIR")).add(issue("I2", "DECISION"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REQUIREMENTS), r, "42")).isNull();
        ObjectNode verified = checks(1);
        r = report(); r.withArray("issue_updates").add(issue("I2", "DECISION").put("evidence", "分流補充說明"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REPORT), r, "42")).isNull();
        assertThat(IssueTracker.checkedRevisionStillValid(flow, verified.path("issue_revision").asText())).isTrue();
        r = report(); r.withArray("issue_updates").add(issue("I1", "REPAIR").put("evidence", "start job 仍在執行"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REPORT), r, "42")).isNull();
        assertThat(IssueTracker.checkedRevisionStillValid(flow, verified.path("issue_revision").asText())).isTrue();
        r = report(); r.withArray("issue_updates").add(issue("I2", "REPAIR"));
        flow.supplements++;
        assertThat(IssueTracker.ingest(flow, node(Gate.REQUIREMENTS), r, "42")).isNull();
        assertThat(IssueTracker.checkedRevisionStillValid(flow, verified.path("issue_revision").asText())).isFalse();
        String recheck = IssueTracker.revision(flow);
        r = report(); r.withArray("issue_updates").add(issue("I3", "REPAIR"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REPORT), r, "42")).isNull();
        assertThat(IssueTracker.checkedRevisionStillValid(flow, recheck)).isFalse();
    }
    @Test void staleReportsAndMalformedBatchesDoNotPartiallyMutateInventory() {
        ObjectNode stale=report();discover(1);
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),stale,"42")).contains("過期");
        ObjectNode r=report();r.withArray("issue_updates").add(issue("I2","REPAIR")).add(issue("I1","EXCLUDED"));
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),r,"42")).isNotNull();
        assertThat(flow.issueInventory).containsOnlyKeys("I1");
    }
    @Test void decisionRequiresNewHumanInputAndScopeExclusionRequiresExplicitChangeGrant() {
        ObjectNode r=report();r.withArray("issue_updates").add(issue("I1","DECISION"));
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),r,"42")).isNull();
        r=report();r.withArray("issue_updates").add(issue("I1","REPAIR"));
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),r,"42")).contains("真人回覆");
        flow.supplements++;
        r=report();r.withArray("issue_updates").add(issue("I1","REPAIR"));
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),r,"42")).isNull();
        r=report();r.withArray("issue_updates").add(issue("I1","EXCLUDED"));
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),r,"42")).contains("降為");
        flow.issueScopeChangeAuthorized=true;
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),r,"42")).isNull();
        assertThat(flow.issueInventory.get("I1").path("scope").asText()).isEqualTo("EXCLUDED");
    }
    /** #1051：負責人已按按鈕回覆，分流節點卻自己把待決問題結案；只差交回需求階段確認，系統改請它修正一次，不再問人。 */
    @Test void ownerAlreadyRepliedSoANonRequirementsNodeIsToldToRouteBackInsteadOfAskingAgain() {
        ObjectNode r = report(); r.withArray("issue_updates").add(issue("I1", "DECISION"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REQUIREMENTS), r, "42")).isNull();
        Node report = node(Gate.REPORT);
        r = report(); r.withArray("issue_updates").add(issue("I1", "REPAIR"));
        String reason = IssueTracker.ingest(flow, report, r, "42");
        assertThat(reason).startsWith(IssueTracker.DECISION_NEEDS_REQUIREMENTS);
        // 還沒有新回覆：維持原本的等人處理。
        assertThat(IssueTracker.formatCorrection(flow, reason)).isNull();

        flow.supplements++;
        assertThat(IssueTracker.ingest(flow, report, r.deepCopy(), "42")).startsWith(IssueTracker.DECISION_NEEDS_REQUIREMENTS);
        assertThat(IssueTracker.formatCorrection(flow, reason)).contains("負責人已在本任務回覆").contains("scope=DECISION")
                .contains("需求節點 " + FlowEngine.requirementsNode(flow));
    }

    static Node routed(Node n, java.util.Map<String, String> routes) {
        return new Node(n.kind(), n.role(), n.schema(), n.scope(), n.gate(), n.workspace(), n.writablePaths(), n.plan(), n.next(),
                n.blocked(), routes, n.requires(), n.maxVisits(), n.timeoutSeconds(), n.maxTurns(), n.instructions(),
                n.localTestNetwork(), n.protectedPathFallback(), n.candidateRoles(), n.skills(), n.consultRoles());
    }
    /** #1057：分流只能交 service／implementation／human，修正提示卻要它填需求節點，照做就因未配置的 route 停下。 */
    @Test void ownerReplyLetsANodeWithoutARequirementsRouteHandBackThroughTheSystemRoute() {
        String requirements = FlowEngine.requirementsNode(flow);
        Node triage = routed(node(Gate.REPORT), java.util.Map.of("service", "service", "human", "human"));
        Node withRoute = routed(node(Gate.REPORT), java.util.Map.of("confirm", requirements, "human", "human"));
        ObjectNode r = report(); r.withArray("issue_updates").add(issue("I1", "DECISION"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REQUIREMENTS), r, "42")).isNull();
        // 負責人還沒回覆：不開系統路線。
        assertThat(IssueTracker.systemRequirementsRoute(flow, triage, requirements)).isNull();
        flow.supplements++;
        assertThat(IssueTracker.systemRequirementsRoute(flow, triage, requirements)).isEqualTo(requirements);
        assertThat(IssueTracker.systemRequirementsRoute(flow, triage, "service")).isNull();
        assertThat(IssueTracker.systemRequirementsRoute(flow, node(Gate.REQUIREMENTS), requirements)).isNull();
        // 已配置路線也須進入相同的決策確認模式，不能重新要求需求變更核准。
        assertThat(IssueTracker.systemRequirementsRoute(flow, withRoute, "confirm")).isEqualTo(requirements);
        assertThat(IssueTracker.requirementsRoute(flow, withRoute)).isEqualTo("confirm");
        assertThat(IssueTracker.requirementsRoute(flow, triage)).isEqualTo(requirements);
        String reason = IssueTracker.DECISION_NEEDS_REQUIREMENTS + "I1";
        assertThat(IssueTracker.formatCorrection(flow, withRoute, reason)).contains("route 填 confirm");
        assertThat(IssueTracker.formatCorrection(flow, triage, reason)).contains("route 填 " + requirements);
        // 待決問題已由需求階段結案後不再放行。
        r = report(); r.withArray("issue_updates").add(issue("I1", "REPAIR"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REQUIREMENTS), r, "42")).isNull();
        assertThat(IssueTracker.systemRequirementsRoute(flow, triage, requirements)).isNull();
    }

    @Test void decisionConfirmationHonorsConfiguredTargetsAndRequiresAnExistingReply() {
        String requirements = FlowEngine.requirementsNode(flow);
        Node triage = routed(node(Gate.REPORT), Map.of("confirm", requirements, requirements, "human"));
        ObjectNode r = report(); r.withArray("issue_updates").add(issue("I1", "DECISION"));
        assertThat(IssueTracker.ingest(flow, node(Gate.REQUIREMENTS), r, "42")).isNull();
        assertThat(IssueTracker.systemRequirementsRoute(flow, triage, "confirm")).isNull();
        flow.supplements++;
        assertThat(IssueTracker.systemRequirementsRoute(flow, triage, "confirm")).isEqualTo(requirements);
        assertThat(IssueTracker.systemRequirementsRoute(flow, triage, requirements)).isNull();
        assertThat(IssueTracker.systemRequirementsRoute(flow, triage, "human")).isNull();
        assertThat(IssueTracker.systemRequirementsRoute(flow, node(Gate.REQUIREMENTS), requirements)).isNull();
    }

    @Test void stoppedDecisionRecoveryRequiresMatchingSavedRouteAndPreservesChangeApproval() {
        discover(1);
        flow.issueInventory.put("I2", issue("I2", "DECISION").put("decision_supplements", 0));
        flow.node = flow.snapshot.definition().nodes().entrySet().stream()
                .filter(e -> e.getValue().gate() == Gate.REPORT).findFirst().orElseThrow().getKey();
        String requirements = FlowEngine.requirementsNode(flow);
        flow.changeTarget = requirements; flow.baselineRevision = "baseline";
        flow.receipts.put(flow.node, json.createObjectNode().put("route", requirements));
        assertThat(IssueTracker.pendingDecisionConfirmation(flow)).isFalse();
        flow.supplements++;
        assertThat(IssueTracker.pendingDecisionConfirmation(flow)).isTrue();
        flow.receipts.put(flow.node, json.createObjectNode().put("route", "human"));
        assertThat(IssueTracker.pendingDecisionConfirmation(flow)).isFalse();
        flow.receipts.put(flow.node, json.createObjectNode().put("route", requirements));
        flow.changeAuthorized = true;
        assertThat(IssueTracker.pendingDecisionConfirmation(flow)).isFalse();
    }

    /** #1035：原任務的計數是 2，新任務從 0 起算，負責人要回覆到第三次才放行。 */
    @Test void inheritedDecisionWaitsForOneNewReplyInTheNewTaskNotThePreviousTaskCount() {
        flow.supplements=2;
        ObjectNode r=report();r.withArray("issue_updates").add(issue("I1","DECISION"));
        assertThat(IssueTracker.ingest(flow,node(Gate.REQUIREMENTS),r,"42")).isNull();
        FlowRun child=new FlowRun(flow.snapshot);IssueTracker.inherit(flow,child);
        child.continuationOf = "42";
        assertThat(IssueTracker.continuationReviewNotice(child, node(Gate.REQUIREMENTS), "43"))
                .contains("I1", "project-verification:1", "保留 DECISION");
        assertThat(IssueTracker.ownerReplyCorrection(child, "43", IssueTracker.DECISION_NEEDS_REQUIREMENTS + "I1"))
                .contains("重新查核", "維持 DECISION");
        assertThat(flow.issueInventory.get("I1").path("decision_supplements").asInt()).isEqualTo(2);
        assertThat(child.issueInventory.get("I1").path("decision_supplements").asInt()).isZero();
        ObjectNode repair=json.createObjectNode().put("issue_revision",IssueTracker.revision(child));
        repair.putArray("issue_checks");repair.putArray("issue_updates").add(issue("I1","REPAIR"));
        // 承接後仍不沿用原任務的決定：沒有新回覆就不能自行改成已決定。
        assertThat(IssueTracker.ingest(child,node(Gate.REQUIREMENTS),repair.deepCopy(),"43")).contains("真人回覆");
        child.supplements++;
        assertThat(IssueTracker.ingest(child,node(Gate.REQUIREMENTS),repair,"43")).isNull();
        assertThat(child.issueInventory.get("I1").path("scope").asText()).isEqualTo("REPAIR");
    }
    @Test void publishedOrTerminalPathsCannotBypassRegisteredOpenIssues() {
        discover(2);
        flow.node="approval";
        assertThat(FlowGates.publicationReason(flow,"head")).contains("待處理");
        flow.node="end";
        assertThat(IssueTracker.completionReason(flow)).contains("不能宣稱");
    }
    @Test void contractIsUniversalFrozenAndOldSnapshotsKeepTheirContract() throws Exception {
        for(String team:List.of("node-web","maven-library","gradle-fullstack")) {
            FlowRun f=new FlowRun(TeamCatalog.load(Path.of("teams/"+team+".json"),k->tmp.toString()));
            assertThat(IssueTracker.enabled(f)).isTrue();
            Node n=f.snapshot.definition().nodes().get(f.snapshot.definition().entry());
            JsonNode schema=json.readTree(IssueTracker.schema(f.snapshot.assets().get(n.schema()),n,f));
            assertThat(schema.path("properties").has("issue_updates")).isTrue();
            assertThat(schema.path("properties").has("work_intent")).isTrue();
            var oldAssets=new LinkedHashMap<>(f.snapshot.assets());oldAssets.remove(IssueTracker.CONTRACT);
            f.snapshot=new Snapshot("old",f.snapshot.definition(),f.snapshot.repository(),oldAssets);
            assertThat(IssueTracker.enabled(f)).isFalse();
            assertThat(IssueTracker.ingest(f,n,json.createObjectNode(),"42")).isNull();
        }
    }
}
