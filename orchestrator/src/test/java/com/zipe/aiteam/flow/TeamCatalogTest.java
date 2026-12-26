package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import java.util.List;
import static org.assertj.core.api.Assertions.*;

class TeamCatalogTest {
    @Test void deliveryLearningDefaultsOnlyForEligibleNewTeams() throws Exception {
        Files.createDirectories(tmp.resolve(".git"));
        copyTree(Path.of("teams"),tmp);
        Path file=tmp.resolve("team.json");
        var team=config();
        var roles=team.path("roles").fieldNames();
        var memory=team.putObject("experienceMemory").put("enabled",true).put("projectId","test")
                .put("learning",true).put("retrieval",true)
                .put("extractorRole",roles.next()).put("verifierRole",roles.next());
        team.putObject("resources").put("enabled",true);
        assertThat(mapper.treeToValue(team,TeamDefinition.class).experienceMemory().deliveryLearning()).isNull();
        mapper.writeValue(file.toFile(),team);
        var enabled=TeamCatalog.load(file,k->tmp.toString());
        assertThat(enabled.definition().experienceMemory().deliveryLearning()).isTrue();
        memory.put("deliveryLearning",true);
        mapper.writeValue(file.toFile(),team);
        assertThat(TeamCatalog.load(file,k->tmp.toString()).revision()).isEqualTo(enabled.revision());
        memory.put("deliveryLearning",false);
        mapper.writeValue(file.toFile(),team);
        assertThat(TeamCatalog.load(file,k->tmp.toString()).definition().experienceMemory().deliveryLearning()).isFalse();
        memory.remove("deliveryLearning");
        for (var flag:List.of("enabled","learning","retrieval")) {
            memory.put(flag,false);
            mapper.writeValue(file.toFile(),team);
            assertThat(TeamCatalog.load(file,k->tmp.toString()).definition().experienceMemory().deliveryLearning()).isNull();
            memory.put(flag,true);
        }
        team.remove("resources");
        mapper.writeValue(file.toFile(),team);
        assertThat(TeamCatalog.load(file,k->tmp.toString()).definition().experienceMemory().deliveryLearning()).isNull();
    }

    @Test void resolutionDefaultsApplyOnlyToTeamFiles() throws Exception {
        Files.createDirectories(tmp.resolve(".git"));
        var team = config();
        var project = (ObjectNode) team.path("project");
        project.remove("autonomy");
        Path file = tmp.resolve("team.json");
        copyTree(Path.of("teams"), tmp);
        mapper.writeValue(file.toFile(), team);
        assertThat(TeamCatalog.load(file, k -> tmp.toString()).definition().project().autonomy().autonomousResolution()).isTrue();
        var autonomy = project.putObject("autonomy").put("reviewCoverage", true);
        mapper.writeValue(file.toFile(), team);
        var defaults = TeamCatalog.load(file, k -> tmp.toString()).definition().project().autonomy();
        assertThat(defaults.autonomousResolution()).isTrue();
        assertThat(defaults.reviewCoverage()).isTrue();
        autonomy.put("autonomousResolution", false);
        mapper.writeValue(file.toFile(), team);
        var disabled = TeamCatalog.load(file, k -> tmp.toString()).definition();
        assertThat(disabled.project().autonomy().autonomousResolution()).isFalse();
        var frozen = mapper.writeValueAsString(disabled);
        assertThat(frozen).doesNotContain("autonomousResolution");
        assertThat(mapper.readValue(frozen, TeamDefinition.class).project().autonomy().autonomousResolution()).isFalse();
    }

    @Test void skillsAreFrozenDeliveredAndPreservedOnRoleChange() throws Exception {
        Files.createDirectories(tmp.resolve("repo/.git"));
        Path teams = tmp.resolve("teams");
        try (var paths = Files.walk(Path.of("teams"))) {
            for (Path path : paths.toList()) {
                Path destination = teams.resolve(Path.of("teams").relativize(path));
                if (Files.isDirectory(path)) Files.createDirectories(destination);
                else Files.copy(path, destination);
            }
        }
        var before = TeamCatalog.load(teams.resolve("gradle-fullstack.json"), key -> tmp.resolve("repo").toString());
        var node = before.definition().nodes().get("service");
        String original = ConfiguredExecutor.skillInstructions(before, node);
        assertThat(original).contains("name: service-build", "本次須");
        assertThat(node.withRole("coordinator").skills()).isEqualTo(node.skills());
        Files.writeString(teams.resolve("skills/service-build/SKILL.md"), "changed skill content");
        var after = TeamCatalog.load(teams.resolve("gradle-fullstack.json"), key -> tmp.resolve("repo").toString());
        assertThat(after.revision()).isNotEqualTo(before.revision());
        assertThat(ConfiguredExecutor.skillInstructions(before, node)).isEqualTo(original);
        assertThat(ConfiguredExecutor.skillInstructions(after, node)).contains("changed skill content");
        assertThatThrownBy(() -> TeamMigration.preview(before, after)).hasMessageContaining("不能原地遷移");
    }

    /** systemOperations 只給實作節點：其他節點、開本機測試網路或未宣告 python3 都在配置載入時擋下。 */
    @Test void systemOperationsAreLimitedToImplementationNodesWithPython() throws Exception {
        Files.createDirectories(tmp.resolve(".git"));
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var base = TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), key -> tmp.toString()).definition();
        assertThat(base.nodes().values()).noneMatch(TeamDefinition.Node::runsSystemOperations);
        java.util.function.BiFunction<String, java.util.function.Consumer<ObjectNode>, TeamDefinition> with = (node, change) -> {
            ObjectNode tree = mapper.valueToTree(base);
            ((ObjectNode) tree.path("nodes").path(node)).put("systemOperations", true);
            change.accept(tree);
            try { return mapper.treeToValue(tree, TeamDefinition.class); } catch (Exception e) { throw new IllegalStateException(e); }
        };
        var ok = with.apply("implementation", t -> {});
        TeamCatalog.validate(ok);
        assertThat(ok.nodes().get("implementation").runsSystemOperations()).isTrue();
        assertThat(mapper.writeValueAsString(base)).doesNotContain("systemOperations");
        assertThatThrownBy(() -> TeamCatalog.validate(with.apply("verification", t -> {}))).hasMessageContaining("systemOperations");
        assertThatThrownBy(() -> TeamCatalog.validate(with.apply("implementation", t -> {
            var tools = (com.fasterxml.jackson.databind.node.ArrayNode) t.path("project").path("requiredTools");
            for (int i = tools.size() - 1; i >= 0; i--) if ("python3".equals(tools.get(i).asText())) tools.remove(i);
        }))).hasMessageContaining("python3");
    }

    @Test void bundledTeamsShareSandboxServiceOffByDefaultWithTeamsDirExpanded() throws Exception {
        Files.createDirectories(tmp.resolve(".git"));
        String root = Path.of("teams").toRealPath().toString().replace('\\', '/');
        for (String team : List.of("gradle-fullstack", "maven-library", "node-web")) {
            var definition = TeamCatalog.load(Path.of("teams/" + team + ".json"), key -> tmp.toString()).definition();
            assertThat(definition.project().serviceTarget()).as(team).isNull();
            assertThat(definition.nodes().get("intake").routes()).as(team).containsEntry("service", "service");
            assertThat(definition.nodes().get("service").gate()).isEqualTo(TeamDefinition.Gate.SERVICE);
            String client = root + "/skills/service-build/scripts/client.py";
            assertThat(definition.project().operations().get("service-start").argv()).as(team)
                    .containsExactly("python3", client, "exec", "ai-team-sandbox/start.sh");
            assertThat(definition.roles().get("infrastructure").tools()).as(team).contains("Bash(python3 " + client + " *)");
        }
        assertThat(Files.readString(Path.of("teams/gradle-fullstack.json"))).doesNotContain("/home/agent");
    }

    @Test void teamsDirIsExpandedInFixedCommandsButNotProse() throws Exception {
        Files.createDirectories(tmp.resolve(".git"));
        Path teams = Files.createDirectories(tmp.resolve("teams"));
        for (String asset : List.of("prompts", "schemas", "skills")) copyTree(Path.of("teams", asset), teams.resolve(asset));
        var json = config();
        ((com.fasterxml.jackson.databind.node.ArrayNode) json.path("project").path("requiredTools")).add("python3");
        ((ObjectNode) json.path("project")).putObject("operations").putObject("probe")
                .put("directory", ".").putArray("nodes").add("implementation");
        ((ObjectNode) json.path("project").path("operations").path("probe")).putArray("argv").add("python3").add("${teams}/x.py");
        ((ObjectNode) json.path("project").path("operations").path("probe")).putArray("writes");
        ((ObjectNode) json.path("project")).put("buildInstructions", "keep ${teams} literal");
        ((ObjectNode) json.path("project").path("verification")).putArray("commands")
                .addArray().add("python3").add("${teams}/verify.py");
        Files.writeString(teams.resolve("team.json"), mapper.writeValueAsString(json));
        var definition = TeamCatalog.load(teams.resolve("team.json"), key -> tmp.toString()).definition();
        assertThat(definition.project().operations().get("probe").argv())
                .containsExactly("python3", teams.toRealPath().toString().replace('\\', '/') + "/x.py");
        assertThat(definition.project().buildInstructions()).isEqualTo("keep ${teams} literal");
        assertThat(definition.project().verification().commands().getFirst())
                .containsExactly("python3", teams.toRealPath().toString().replace('\\', '/') + "/verify.py");
    }

    static void copyTree(Path from, Path to) throws Exception {
        try (var paths = Files.walk(from)) {
            for (Path path : paths.toList()) {
                Path destination = to.resolve(from.relativize(path).toString());
                if (Files.isDirectory(path)) Files.createDirectories(destination);
                else Files.copy(path, destination);
            }
        }
    }

    @Test void skillsDoNotExpandPathsAndOldNodesStillWork() throws Exception {
        var json = config();
        var node = (ObjectNode) json.path("nodes").path("implementation");
        assertThat(mapper.treeToValue(json, TeamDefinition.class).nodes().get("implementation").skills()).isNull();
        node.putArray("skills").add("../outside/SKILL.md");
        assertThatThrownBy(() -> validate(json)).hasMessageContaining("skill");
        node.putArray("skills").add("skills/build/SKILL.md").add("skills/build/SKILL.md");
        assertThatThrownBy(() -> validate(json)).hasMessageContaining("不得重複");
    }

    @Test void designBlockCanBeTriagedWithoutBypassingPrerequisites() throws Exception {
        for (String team : List.of("gradle-fullstack", "maven-library")) {
            var definition = mapper.readValue(Files.readString(Path.of("teams/" + team + ".json")), TeamDefinition.class);
            TeamCatalog.validate(definition);
            assertThat(definition.nodes().get("design").blocked()).as(team).isEqualTo("triage");
            assertThat(definition.nodes().get("design").routes()).as(team).containsEntry("human", "human");
            assertThat(definition.nodes().get("triage").routes()).as(team).containsEntry("design", "design").containsEntry("plan", "plan");
            assertThat(definition.nodes().get("implementation").requires()).as(team).contains("plan");
        }
    }
    @Test void deployedTeamsEnableCollaborationWhileNodeExampleStaysOptOut() throws Exception {
        for (String team : List.of("gradle-fullstack", "maven-library")) {
            var definition = mapper.readValue(Files.readString(Path.of("teams/" + team + ".json")), TeamDefinition.class);
            TeamCatalog.validate(definition);
            assertThat(definition.collaboration()).as(team).isNotNull();
            assertThat(definition.nodes().get("triage").consultRoles()).as(team).isNotEmpty();
        }
        assertThat(mapper.readValue(Files.readString(Path.of("teams/node-web.json")), TeamDefinition.class).collaboration()).isNull();
    }
    @Test void sharedInstructionsAreFrozenForEveryBundledTeamAndOmittedWhenUnset() throws Exception {
        Files.createDirectories(tmp.resolve(".git"));
        for (String team : List.of("gradle-fullstack", "maven-library", "node-web")) {
            var snapshot = TeamCatalog.load(Path.of("teams/" + team + ".json"), key -> tmp.toString());
            assertThat(snapshot.definition().sharedInstructions()).as(team).isEqualTo("prompts/shared.md");
            assertThat(snapshot.assets().get("prompts/shared.md")).as(team).contains("任務效率", "工作分類", "專案規則修正要求", "規則未執行");
            // PM 角色也負責分流：需求專用的規則掛在需求節點，分流不必每次重讀。
            assertThat(snapshot.definition().roles().get("coordinator").prompt()).as(team).isEqualTo("prompts/coordinator.md");
            assertThat(snapshot.definition().nodes().get("intake").instructions()).as(team).isEqualTo("prompts/intake.md");
            assertThat(snapshot.assets().get("prompts/coordinator.md")).as(team).doesNotContain("acceptance_items");
            assertThat(snapshot.assets().get("prompts/intake.md")).as(team).contains("acceptance_items");
        }
        var config = config(); config.remove("sharedInstructions");
        assertThat(mapper.writeValueAsString(mapper.treeToValue(config, TeamDefinition.class))).doesNotContain("sharedInstructions");
    }
    @Test void springBuilderCanBuildDocsWithoutBroadNpmOrPmWriteAccess() throws Exception {
        var definition = mapper.readValue(Files.readString(Path.of("teams/maven-library.json")), TeamDefinition.class);
        TeamCatalog.validate(definition);
        assertThat(definition.roles().get("builder").tools()).contains("Bash(npm ci)", "Bash(npm run build)")
                .doesNotContain("Bash(npm *)", "Bash(npx *)");
        assertThat(definition.roles().get("coordinator").tools()).doesNotContain("Write", "Edit", "Bash(npm run build)");
        assertThat(definition.project().requiredTools()).contains("node", "npm");
        assertThat(definition.project().cachePaths()).contains(".npm");
    }
    @Test void bundledTeamsHaveNoInspectionToolWarnings() throws Exception {
        for (String name : java.util.List.of("maven-library", "gradle-fullstack")) {
            var definition = mapper.readValue(Files.readString(Path.of("teams/" + name + ".json")), TeamDefinition.class);
            assertThat(TeamCatalog.warnings(definition)).as(name).isEmpty();
        }
        // node-web 是功能全關的對照組：只會提醒沒設改派，沒有查核工具的警告。
        var nodeWeb = mapper.readValue(Files.readString(Path.of("teams/node-web.json")), TeamDefinition.class);
        assertThat(TeamCatalog.warnings(nodeWeb)).isNotEmpty().allMatch(w -> w.contains("protectedPathFallback"));
    }
    @Test void warnsWhenClaudeImplementerHasNoProtectedPathFallback() throws Exception {
        // #1002：spring-starters 沒設改派，改 .claude/rules 的任務只能停給真人；建配置時就要看得到。
        var json = (ObjectNode) mapper.readTree(Files.readString(Path.of("teams/maven-library.json")));
        ((ObjectNode) json.path("nodes").path("implementation")).remove("protectedPathFallback");
        assertThat(TeamCatalog.warnings(mapper.treeToValue(json, TeamDefinition.class)))
                .anyMatch(w -> w.contains("節點 implementation") && w.contains("protectedPathFallback"));
        // 實作角色本來就不是 Claude Code 時寫得了這些路徑，不提醒。
        ((ObjectNode) json.path("nodes").path("implementation")).put("role", "builder_codex");
        assertThat(TeamCatalog.warnings(mapper.treeToValue(json, TeamDefinition.class))).isEmpty();
    }
    @Test void warnsWhenAReadOnlyJudgingNodesRoleCannotInspectAnything() throws Exception {
        // 新專案常見的錯：分流／審查角色只給 Read/Grep/Glob，執行時一查 git 就被工具遭拒規則作廢。
        var json = (ObjectNode) mapper.readTree(Files.readString(Path.of("teams/maven-library.json")));
        var tools = ((ObjectNode) json.path("roles").path("coordinator")).putArray("tools");
        tools.add("Read").add("Grep").add("Glob");
        var definition = mapper.treeToValue(json, TeamDefinition.class);

        assertThat(TeamCatalog.warnings(definition))
                .anyMatch(w -> w.contains("節點 triage") && w.contains("coordinator") && w.contains("Bash(git log *)"));
    }
    @Test void qaModelEffortAndOldSnapshotCompatibility() throws Exception {
        var definition = mapper.readValue(Files.readString(Path.of("teams/maven-library.json")), TeamDefinition.class);
        TeamCatalog.validate(definition);
        var qa = definition.roles().get("tester");
        assertThat(qa.model()).isEqualTo("gpt-5.6-sol");
        assertThat(qa.reasoningEffort()).isEqualTo("medium");
        assertThat(qa.executionLabel()).contains("gpt-5.6-sol", "medium", "要求值");
        var old = config();
        assertThat(mapper.treeToValue(old, TeamDefinition.class).roles().get("builder").reasoningEffort()).isNull();
        validate(old);
        var role = (ObjectNode)old.path("roles").path("builder");
        role.put("reasoningEffort", "medium");
        assertThatThrownBy(() -> validate(old)).hasMessageContaining("僅支援 codex");
        role.put("runtime", "codex").put("reasoningEffort", "invalid");
        assertThatThrownBy(() -> validate(old)).hasMessageContaining("不支援的 reasoningEffort");
    }
    @TempDir Path tmp;
    ObjectMapper mapper = new ObjectMapper();
    ObjectNode config() throws Exception { return (ObjectNode)mapper.readTree(Files.readString(Path.of("teams/node-web.json"))); }
    void validate(ObjectNode config) throws Exception { TeamCatalog.validate(mapper.treeToValue(config, TeamDefinition.class)); }
    @Test void nodeProjectAddsFrontendAndReplacesReviewerWithoutJavaChanges() throws Exception {
        Files.createDirectories(tmp.resolve(".git"));
        var snapshot = TeamCatalog.load(Path.of("teams/node-web.json"), key -> tmp.toString());
        assertThat(snapshot.definition().roles()).containsKeys("frontend", "security_auditor").doesNotContainKeys("architect", "inspector");
        assertThat(snapshot.definition().project().protectedPaths()).contains("src/**", "package.json").doesNotContain("**/pom.xml");
        assertThat(snapshot.assets()).containsKeys("prompts/plan.md", "prompts/triage.md");
    }
    /** browser-e2e.md 的 node-web 配置片段必須能通過載入檢查，文件與驗證規則不能各說各話。 */
    @Test void browserE2eSnippetFromDocsIsValid() throws Exception {
        var config = config();
        var project = (ObjectNode)config.path("project");
        ((com.fasterxml.jackson.databind.node.ArrayNode)project.path("cachePaths")).add(".cache/ms-playwright");
        var ops = (ObjectNode)project.path("operations");
        ops.set("e2e-browsers", mapper.readTree("""
                {"nodes":["implementation","frontend"],"directory":".","argv":["npm","exec","--","playwright","install","--only-shell","chromium"],"writes":[]}"""));
        ops.set("e2e", mapper.readTree("""
                {"nodes":["implementation","frontend","verification"],"directory":".","argv":["npm","run","test:e2e"],"writes":["test-results","playwright-report"]}"""));
        ((com.fasterxml.jackson.databind.node.ArrayNode)config.path("nodes").path("verification").path("writablePaths"))
                .add("test-results/**").add("playwright-report/**");
        var commands = (com.fasterxml.jackson.databind.node.ArrayNode)project.path("verification").path("commands");
        commands.add(mapper.readTree("[\"npm\",\"exec\",\"--\",\"playwright\",\"install\",\"--only-shell\",\"chromium\"]"));
        commands.add(mapper.readTree("[\"npm\",\"run\",\"test:e2e\"]"));
        config.set("attachments", mapper.readTree("""
                {"maxFiles":10,"maxBytes":10485760,"allow":["test-results/**","playwright-report/**"],"deny":[]}"""));
        validate(config);
        // 沒有寫入範圍時應被擋下：驗收節點不能把產物寫到 writablePaths 以外。
        ((ObjectNode)config.path("nodes").path("verification")).putArray("writablePaths").add("tests/**");
        assertThatThrownBy(() -> validate(config)).isInstanceOf(IllegalArgumentException.class);
    }
    @Test void missingRoleReferenceRejected() throws Exception {
        var config = config(); ((ObjectNode)config.path("roles")).remove("frontend");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("不存在角色");
    }
    @Test void deletingMandatoryReviewRejected() throws Exception {
        var config = config(); ((ObjectNode)config.path("nodes").path("approval")).putArray("requires").add("implementation").add("plan").add("verification");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("不可省略");
    }
    @Test void unsafeFilesystemPolicyRejected() throws Exception {
        var config = config(); ((ObjectNode)config.path("nodes").path("verification")).putArray("writablePaths").add("../../.ssh/**");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("不安全");
    }
    @Test void writableReviewerRejected() throws Exception {
        var config = config(); ((ObjectNode)config.path("nodes").path("review")).put("scope", "LIMITED");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("唯讀");
    }
    @Test void missingTransitionRejected() throws Exception {
        var config = config(); ((ObjectNode)config.path("nodes").path("review")).put("next", "missing");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("不存在");
    }
    @Test void unboundedRetryRejected() throws Exception {
        var config = config(); config.put("maxTransitions", 999);
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("1..64");
    }
    @Test void nodeTimeoutAllowsOneHourButNotMore() throws Exception {
        var config = config(); ((ObjectNode)config.path("nodes").path("implementation")).put("timeoutSeconds", 3600);
        validate(config);
        ((ObjectNode)config.path("nodes").path("implementation")).put("timeoutSeconds", 3601);
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("節點資源上限無效");
    }
    @Test void autonomyIsOptionalButBounded() throws Exception {
        var config = config();
        ((ObjectNode)config.path("project")).set("autonomy", mapper.readTree("{\"modelTimeoutRecoveries\":2,\"maxTimeoutSeconds\":3600,"
                + "\"verificationContinuations\":2,\"requirementChangeOptions\":true,\"channelCommandRouting\":true}"));
        validate(config);
        ((ObjectNode)config.path("project").path("autonomy")).put("modelTimeoutRecoveries", 4);
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("project.autonomy");
        ((ObjectNode)config.path("project").path("autonomy")).put("modelTimeoutRecoveries", 2).put("maxTimeoutSeconds", 3601);
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("project.autonomy");
    }
    @Test void resolutionDefaultsOnWithoutChangingOtherRecoverySettings() throws Exception {
        Files.createDirectories(tmp.resolve(".git"));
        assertThat(TeamCatalog.load(Path.of("teams/gradle-fullstack.json"), key -> tmp.toString()).definition().project().autonomy())
                .isEqualTo(new TeamDefinition.Autonomy(2, 3600, 2, true, true, true, 2, true, false, false, true, true));
        // 除了自主排錯，maven-library 另開延後驗收，node-web 其餘選項均停用。
        for (String team : java.util.List.of("maven-library"))
            assertThat(TeamCatalog.load(Path.of("teams/" + team + ".json"), key -> tmp.toString()).definition().project().autonomy())
                    .isEqualTo(new TeamDefinition.Autonomy(0, 0, 0, false, false, true, 0, false, false, false, true));
        assertThat(TeamCatalog.load(Path.of("teams/node-web.json"), key -> tmp.toString()).definition().project().autonomy())
                .isEqualTo(new TeamDefinition.Autonomy(0, 0, 0, false, false, false, 0, false, false, false, true));
    }
    @Test void broadCacheWriteRejected() throws Exception {
        var config = config(); ((ObjectNode)config.path("project")).putArray("cachePaths").add(".ssh");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("快取");
    }
    @Test void relativeGlobWorksForJavaAndOtherStacks() {
        assertThat(PathRules.matches("**/src/test/**", "src/test/A.java")).isTrue();
        assertThat(PathRules.matches("**/src/test/**", "module/src/test/A.java")).isTrue();
        assertThat(PathRules.matches("tests/**", "tests/email.test.ts")).isTrue();
        assertThat(PathRules.matches("tests/**", "src/main/email.ts")).isFalse();
    }
    @Test void serializedIdentityAcceptsNewRoleAndOldEnumStrings() throws Exception {
        var type = com.zipe.aiteam.slack.SlackNotifier.Identity.class;
        assertThat(mapper.readValue("\"FRONTEND\"", type).name()).isEqualTo("FRONTEND");
        assertThat(mapper.readValue("\"QA\"", type)).isEqualTo(com.zipe.aiteam.slack.SlackNotifier.Identity.QA);
    }
    @Test void sameRoleCannotImplementAndIndependentlyApproveItself() throws Exception {
        var config = config(); ((ObjectNode)config.path("nodes").path("review")).put("role", "builder");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("獨立審查");
    }
    @Test void shellInjectionInToolNameRejectedAtLoad() throws Exception {
        var config = config(); ((ObjectNode)config.path("project")).putArray("requiredTools").add("npm;curl example.com");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("requiredTools");
    }
    @Test void v2CannotOmitIndependentCommandEvidence() throws Exception {
        var config = config(); ((ObjectNode)config.path("project")).remove("verification");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("獨立驗證");
    }
    @Test void v2CannotSkipRequirementsAtPublication() throws Exception {
        var config = config(); ((ObjectNode)config.path("nodes").path("approval")).putArray("requires")
                .add("implementation").add("frontend").add("plan").add("verification").add("review");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("需求基準");
    }
    @Test void dependencyCycleRejectedInsteadOfInfiniteRecursion() throws Exception {
        var config = config(); ((ObjectNode)config.path("nodes").path("intake")).putArray("requires").add("plan");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("循環");
    }
    @Test void docOnlyPathsMustBeNarrowAndRelative() throws Exception {
        for (String bad : new String[]{"**", "**/*", "*", "../x/**", "/abs/**", ".git/**", "a\\b"}) {
            var config = config();
            ((ObjectNode)config.path("project").path("verification")).putArray("docOnlyPaths").add(bad);
            assertThatThrownBy(() -> validate(config)).as(bad).hasMessageContaining("docOnlyPaths");
        }
        var config = config();
        ((ObjectNode)config.path("project").path("verification")).putArray("docOnlyPaths").add(".agents/**").add("*.md").add("docs/**");
        validate(config);
        var empty = config();
        ((ObjectNode)empty.path("project").path("verification")).putArray("docOnlyPaths");
        assertThatThrownBy(() -> validate(empty)).hasMessageContaining("docOnlyPaths");
    }
    @Test void implementationCannotBypassTestPlan() throws Exception {
        var config = config(); ((ObjectNode)config.path("nodes").path("implementation")).putArray("requires").add("intake");
        assertThatThrownBy(() -> validate(config)).hasMessageContaining("實作必須相依於測試計畫");
    }
}
