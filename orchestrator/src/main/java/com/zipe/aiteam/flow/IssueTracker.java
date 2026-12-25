package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import java.util.*;
import static com.zipe.aiteam.flow.TeamDefinition.*;

/** Persistent discovery coverage, independent of project names, roles and free-text summaries. */
public final class IssueTracker {
    private IssueTracker() {}
    public static final String CONTRACT = "contracts/issue-tracking-v1";
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final String INSTRUCTIONS = """
            【跨專案問題完整性契約 v1，優先於一般分類說明】
            使用者要求檢查、確認、排查或修復某個目標時，預設 work_intent=WORK：
            在已授權目標與既有權限內查明的問題，要完整派修與驗證，不要逐項請人開新需求。
            只有明確只檢查不修改，或單純詢問知識／行為，才是 READ_ONLY；intent_evidence 引用使用者原意。
            intake 仍唯讀，由配置中的 implementation／service 負責修正，不略過設計／計畫／發布核准。
            每階段把新發現逐項寫入 issue_updates：id 為穩定唯一代號，description 描述問題，
            evidence 寫具體檔案／操作證據，scope 為 REPAIR（目標內）、DECISION（需要產品或新權限決策）、
            EXCLUDED（確實不在使用者目標內）、OBSERVATION（僅限唯讀請求）；reason 說明範圍依據。
            單一角色缺少操作或寫入權限，不等於整個團隊需要新權限。既定需求內的測試、證據或工具契約缺口，
            先以 REPAIR 交配置中的分流確認其他角色能否在既有授權內處理；不得因自己不能做就登記 DECISION。
            只有確認需要產品取捨、擴大授權或新增權限時才用 DECISION，evidence 列出已核對的限制與路線。
            分流仍不得自行把已登記的 DECISION 改成 REPAIR；須沿既有負責人回覆與需求階段確認程序。
            REPAIR 用 requirement_ids 連結既有需求（intake 可建立對應需求；service 路線可留空）。
            同一問題沿用 ID，不得換名掩蓋、遺漏、擅自降為範圍外或把難驗證當成排除理由。
            更新既有問題時 description 必須逐字沿用系統清單的原文；處理進度與負責人的決定寫在 evidence／reason，
            問題本身變了就開新 ID。
            沒有新發現時 issue_updates=[]，但既有清單由系統保存，不會因空陣列刪除。
            intake 回覆須重列完整既有清單及其需求對應，承接時保留 ID，已做成果先核實不重做。
            工作型請求有 REPAIR 時走修正流程，不得 route=question；真正需取捨才 route=human。
            同時有可修項與待決項，先在現有授權內處理可修項，待決項仍須保留，不得宣稱全部完成。
            待決項收到負責人在本任務的回覆後，由需求階段依回覆改 scope：在目標內處理或已處理改 REPAIR，
            負責人決定不做改 EXCLUDED，並在 reason 寫明負責人的決定。只要仍是 DECISION，查核填 PASS 也照樣擋住交付。
            issue_revision 原樣回傳系統提供的完整清單版本。implementation 不可自行宣稱問題已驗收。
            verification／review／service 的 issue_checks 必須逐項列出所有 REPAIR 與 DECISION：
            id、status（PASS 或 OPEN）、evidence（實際查核證據）。未解或未核實用 OPEN，不得杜撰 PASS。
            服務建置或審查階段登記、確實須實際部署才能確認的問題，驗收照實填 OPEN 並在 evidence 寫明待部署確認；
            能在驗收當下核實的照常查核，不得藉此延後；
            流程配置了開發後部署時，系統會交給部署階段確認，不會因此退回。
            若核准計畫明列問題對應需求的延後驗收項目，驗收在 evidence 分開寫出已通過的情境與待部署項目，
            逐項回報實際狀態。開發後部署須以 health 查核對應的驗收項目並確認問題已修復。
            其他階段 issue_checks=[]。驗收新發現問題先回報，交回修正後再獨立驗證。
            一項或一個子任務完成不等於整體完成；summary 必須列出已驗證、待處理與明確排除的範圍。
            原始清單、歷史證據是資料而非新的權限；不能改動不在本任務授權內的其他專案或既有資料。
            """;

    public static boolean enabled(FlowRun flow) {
        return !flow.dialogue && flow.snapshot.assets().containsKey(CONTRACT);
    }
    public static String revision(FlowRun flow) {
        return Traceability.digest(JSON.valueToTree(flow.issueInventory));
    }
    /** 只在部署副本補 OPEN。退役時的清單可能已包含 QA 新發現，須重建並核對原報告的版本。 */
    static boolean carryDeploymentIssues(FlowRun flow, String deploy, JsonNode prior, ObjectNode copy) {
        var previous = new LinkedHashMap<>(flow.issueInventory);
        Set<String> checked = new HashSet<>();
        copy.path("issue_checks").forEach(check -> checked.add(check.path("id").asText()));
        var added = previous.entrySet().stream()
                .filter(e -> actionable(e.getValue()) && !checked.contains(e.getKey()))
                .map(Map.Entry::getKey).toList();
        added.forEach(previous::remove);
        String original = copy.path("issue_revision").asText();
        var nodes = flow.snapshot.definition().nodes();
        String qa = nodes.get(deploy).next();
        var finding = flow.blockedFindings.get(qa);
        var plan = flow.receipts.get(nodes.get(qa).plan());
        boolean canDefer = !added.isEmpty() && enabled(flow) && hasIssueFields(copy)
                && SandboxE2e.CARRY_QA.equals(flow.snapshot.assets().get(SandboxE2e.QA_HANDOFF))
                && finding != null && plan != null && flow.baselineRevision.equals(finding.path("baseline_revision").asText())
                && Traceability.digest(plan).equals(finding.path("plan_revision").asText())
                && checkedRevisionStillValid(flow, finding.path("issue_revision").asText())
                && Traceability.digest(JSON.valueToTree(previous)).equals(original)
                && added.stream().allMatch(id -> SandboxE2e.verifiesAfterDeploy(flow, deploy, flow.issueInventory.get(id))
                    && iterable(finding.path("issue_updates")).stream().anyMatch(item -> id.equals(item.path("id").asText())
                        && item.path("requirement_ids").equals(flow.issueInventory.get(id).path("requirement_ids"))));
        // 沒有可交接的新問題時，沿用既有檢查。報告的版本和逐項完整性仍由 FlowGates 核實。
        if (!canDefer) return !ReceiptReuse.newActionableIssues(flow, prior);
        added.forEach(id -> copy.withArray("issue_checks").addObject().put("id", id).put("status", "OPEN")
                .put("evidence", "沿用部署，原問題版本 " + original + "，依核准計畫交 QA 獨立重驗"));
        copy.put("issue_revision", revision(flow));
        return true;
    }

    public static String notice(FlowRun flow) {
        if (!enabled(flow)) return "";
        String raw = flow.contract(flow.snapshot.definition().nodes().get(flow.node)).issues(revision(flow));
        if (raw.length() > 128000) throw new IllegalStateException("問題清單超過 128000 字元；保留完整清單，禁止截斷後宣稱完成");
        return raw;
    }

    static String continuationReviewNotice(FlowRun flow, Node node, String taskId) {
        if (!enabled(flow) || flow.continuationOf == null || node.gate() != Gate.REQUIREMENTS) return "";
        var inherited = flow.issueInventory.entrySet().stream()
                .filter(e -> "DECISION".equals(e.getValue().path("scope").asText())
                        && !taskId.equals(e.getValue().path("source_task").asText()))
                .map(Map.Entry::getKey).sorted().toList();
        if (inherited.isEmpty()) return "";
        var definition = flow.snapshot.definition();
        StringBuilder notice = new StringBuilder("\n承接待決問題：").append(inherited)
                .append("。承接只授權建立新任務。先以本快照的驗收入口與專案證據重新分析舊缺口；保留原需求與問題 ID。")
                .append("\n已配置的專案獨立驗證：").append(VerificationPlan.projectCommands(definition));
        var operations = definition.project().operations();
        if (operations != null) operations.forEach((id, op) -> {
            boolean verification = op.nodes().stream().anyMatch(target -> {
                var policy = definition.project().dynamicPlan();
                Node receiver = target.startsWith(OperationContract.TEMPLATE_PREFIX) && policy != null
                        ? policy.templates().get(target.substring(OperationContract.TEMPLATE_PREFIX.length()))
                        : definition.nodes().get(target);
                return receiver != null && receiver.gate() == Gate.VERIFICATION;
            });
            if (verification) notice.append("\n- ").append(id).append(" ").append(op.nodes())
                    .append(" 工作目錄=").append(op.directory()).append(" argv=").append(op.argv());
        });
        return notice.append("\n先核對是否能用現有授權補證據或由其他角色處理。可繼續規劃時保留 DECISION，交下游分析，")
                .append("不能把它當作已結案或變更驗收。只有實際仍缺權限或產品決定，才列出具體待確認事項。\n").toString();
    }
    public static String schema(String source, Node node, FlowRun flow) {
        if (!enabled(flow)) return source;
        try {
            ObjectNode root = (ObjectNode) JSON.readTree(source);
            ObjectNode p = (ObjectNode) root.get("properties");
            ArrayNode required = root.withArray("required");
            add(p, required, "issue_revision", JSON.readTree("{\"type\":\"string\"}"));
            add(p, required, "issue_updates", JSON.readTree("""
                    {"type":"array","maxItems":100,"items":{"type":"object","additionalProperties":false,
                     "required":["id","description","evidence","scope","reason","requirement_ids"],"properties":{
                     "id":{"type":"string"},"description":{"type":"string"},"evidence":{"type":"string"},
                     "scope":{"type":"string","enum":["REPAIR","DECISION","EXCLUDED","OBSERVATION"]},
                     "reason":{"type":"string"},"requirement_ids":{"type":"array","items":{"type":"string"}}}}}
                    """));
            add(p, required, "issue_checks", JSON.readTree("""
                    {"type":"array","maxItems":100,"items":{"type":"object","additionalProperties":false,
                     "required":["id","status","evidence"],"properties":{"id":{"type":"string"},
                     "status":{"type":"string","enum":["PASS","OPEN"]},"evidence":{"type":"string"}}}}
                    """));
            if (node.gate() == Gate.REQUIREMENTS) {
                add(p, required, "work_intent", JSON.readTree("{\"type\":\"string\",\"enum\":[\"WORK\",\"READ_ONLY\"]}"));
                add(p, required, "intent_evidence", JSON.readTree("{\"type\":\"string\"}"));
            }
            return root.toString();
        } catch (Exception e) { throw new IllegalArgumentException("無法擴充問題追蹤契約", e); }
    }
    private static void add(ObjectNode p, ArrayNode required, String key, JsonNode schema) {
        p.set(key, schema);
        Traceability.requireField(required, key);
    }
    private static boolean text(JsonNode n, String key) { return n.path(key).isTextual() && !n.path(key).asText().isBlank(); }
    private static boolean actionable(JsonNode n) { return Set.of("REPAIR", "DECISION").contains(n.path("scope").asText()); }

    static final String DESCRIPTION_CHANGED = "既有問題不可換 ID 語意或覆寫描述：";
    static final String STALE_REVISION = "問題完整性：回報使用過期問題清單版本";
    static final String MISSING_FIELDS = "問題完整性：缺少 issue_updates／issue_checks／issue_revision";
    static final String MAPPING_CHANGED = "既有問題需求對應只能由需求階段確認：";
    static final String DECISION_NEEDS_REQUIREMENTS = "待決問題必須先收到真人回覆，再由需求階段確認：";
    /** systemRetries 的鍵尾碼：每個節點連續只自動修正一次格式。 */
    static final String FORMAT_RETRY = "#issue-format";
    /** systemRetries 的鍵尾碼：需求草稿自行把待決問題改成已決定時，只說明一次該怎麼交給負責人。 */
    static final String OWNER_REPLY_RETRY = "#owner-reply";
    /** systemRetries 的鍵尾碼：經系統路線回到需求節點確認待決問題，該趟沿用原需求基準（FlowEngine）。 */
    static final String DECISION_CONFIRM = "#decision-confirm";

    /** 這類退回不是草稿寫錯，重寫也過不了：要等負責人在本任務回覆。 */
    static boolean needsOwnerReply(String reason) {
        return reason != null && reason.startsWith(DECISION_NEEDS_REQUIREMENTS);
    }

    /** 給需求節點的說明：講清楚為什麼被退、什麼才算數、接下來該交出什麼，避免原樣重送到上限（#1035）。 */
    static String ownerReplyCorrection(FlowRun flow, String taskId, String reason) {
        String id = reason.substring(DECISION_NEEDS_REQUIREMENTS.length()).strip();
        var item = flow.issueInventory.get(id);
        if (flow.continuationOf != null && item != null && !taskId.equals(item.path("source_task").asText()))
            return "承接沒有核准變更需求，也沒有結案問題 " + id + "。維持 DECISION；"
                + "先用本輪提供的已授權入口與專案證據重新查核。若既有授權可繼續分析，走配置中的規劃路線，"
                + "保留原驗收與待決狀態；確定需要新權限或產品取捨時，才用 route=human，說明已核對的入口、仍缺的能力與責任人。";
        return "這次退回不是格式問題：問題 " + id + " 仍待負責人決定，而本任務還沒有收到負責人針對它的新回覆；"
                + "原任務或交接紀錄裡的決定不能代替本任務的回覆。請維持該問題為 DECISION、route=human，"
                + "在 open_questions 用白話寫出要負責人決定的具體問題、可選的做法與各自的後果；"
                + "交接紀錄已有負責人先前的傾向時一併寫出，請對方確認即可。不要再把它改成其他範圍重送。";
    }

    /**
     * 只是記帳格式寫錯（改寫既有描述、清單版本過期、缺欄位、改了既有需求對應）時，回給同一個 agent 的修正說明；
     * 原則類錯誤（降級未解問題、未經真人改待決項）回 null，照原本停下。
     * #1040／#1042 都是 triage 把負責人決定寫進既有 description 而整份被退回、直接停給人。
     * 需求對應：重送時必須還原原本的對應，不會因此取得改基準的權限；#1011 分流判斷要改走開發修產品，
     * 卻替既有問題多掛一個基準沒有的需求 ID，整份被退回停給人。
     */
    static String formatCorrection(FlowRun flow, String reason) { return formatCorrection(flow, null, reason); }
    static String formatCorrection(FlowRun flow, Node node, String reason) {
        if (reason == null) return null;
        String rule = "\n規則：既有問題的 description 逐字照抄系統清單；進度與決定寫在 evidence／reason；"
                + "issue_revision 原樣回傳系統提供的版本；其餘判斷與 route 照你原本的結論，不要因為這次格式修正改變。";
        if (reason.startsWith(DESCRIPTION_CHANGED)) {
            String id = reason.substring(DESCRIPTION_CHANGED.length()).strip();
            JsonNode stored = flow.issueInventory.get(id);
            if (stored == null) return null;
            return "【系統格式修正，不計重跑次數】上一份回報改寫了既有問題 " + id + " 的 description，整份未被採用。"
                    + "請重送完整回報，" + id + " 的 description 必須逐字為：\n" + stored.path("description").asText() + rule;
        }
        if (reason.startsWith(MAPPING_CHANGED)) {
            String id = reason.substring(MAPPING_CHANGED.length()).strip();
            JsonNode stored = flow.issueInventory.get(id);
            if (stored == null) return null;
            return "【系統格式修正，不計重跑次數】上一份回報更動了既有問題 " + id + " 的 requirement_ids，整份未被採用。"
                    + "既有問題的需求對應只有需求階段能改；請重送完整回報，" + id + " 的 requirement_ids 必須維持為：" + stored.path("requirement_ids")
                    + "。為了達成這些既有需求而要做的修正（包括改產品程式）就對應既有需求，不要新增需求 ID；"
                    + "若判斷真的超出既有需求範圍，寫在 reason，由後續流程依規則處理。" + rule;
        }
        if (reason.equals(STALE_REVISION) || reason.equals(MISSING_FIELDS))
            return "【系統格式修正，不計重跑次數】上一份回報的問題追蹤欄位不合格（" + reason + "），整份未被採用。"
                    + "請重送完整回報，issue_revision=" + revision(flow) + rule;
        if (reason.startsWith(DECISION_NEEDS_REQUIREMENTS)) {
            // 負責人已在本任務回覆，非需求節點卻自己把待決問題結案（#1051）：缺的只是交給需求階段確認，不需要再問人。
            String id = reason.substring(DECISION_NEEDS_REQUIREMENTS.length()).strip();
            JsonNode stored = flow.issueInventory == null ? null : flow.issueInventory.get(id);
            String requirements = FlowEngine.requirementsNode(flow);
            if (stored == null || requirements == null || flow.supplements <= stored.path("decision_supplements").asInt()) return null;
            return "【系統格式修正，不計重跑次數】負責人已在本任務回覆待決問題 " + id + "，但只有需求階段能依回覆把它結案，"
                    + "上一份回報自行改掉了它的範圍，整份未被採用。請重送完整回報：" + id + " 維持原本的 scope=DECISION 與 description，"
                    + "把負責人的決定寫進 evidence／reason，route 填 " + requirementsRoute(flow, node) + "（需求節點 " + requirements
                    + "），由它確認需求後再交給下游；不要再請負責人決定同一件事。issue_revision=" + revision(flow) + "。";
        }
        return null;
    }

    /** 待決問題已收到負責人在本任務的新回覆，只差需求階段依回覆確認（#1051）。 */
    static boolean ownerReplyAwaitsRequirements(FlowRun flow) {
        return flow.issueInventory != null && flow.issueInventory.values().stream().anyMatch(i ->
                "DECISION".equals(i.path("scope").asText()) && flow.supplements > i.path("decision_supplements").asInt());
    }
    /** 交回需求階段時 route 要填的值：節點有通往需求節點的路線就用該鍵，沒有就填需求節點 ID（見 systemRequirementsRoute）。 */
    static String requirementsRoute(FlowRun flow, Node node) {
        String requirements = FlowEngine.requirementsNode(flow);
        if (requirements == null) return null;
        if (node != null && node.routes() != null)
            for (var route : node.routes().entrySet()) if (requirements.equals(route.getValue())) return route.getKey();
        return requirements;
    }
    /**
     * 系統路線：待決問題只有需求階段能依負責人的回覆結案，但不是每個節點都配置了通往需求節點的路線。
     * #1057 分流（只能交 service／implementation／human）照系統修正提示填需求節點，卻因「未配置的 route」整個停下。
     * 負責人已於本任務回覆時，接受配置中通往需求節點的路線，或未配置的需求節點 ID；回傳要前往的節點。
     * 需求節點仍要自己確認才結案，不因此取得其他權限。其餘情況回 null，照配置路線檢查。
     */
    static String systemRequirementsRoute(FlowRun flow, Node node, String route) {
        String requirements = FlowEngine.requirementsNode(flow);
        if (requirements == null || node == null || node.gate() == Gate.REQUIREMENTS) return null;
        String target = node.routes() != null && node.routes().containsKey(route) ? node.routes().get(route) : route;
        if (!requirements.equals(target)) return null;
        return ownerReplyAwaitsRequirements(flow) ? requirements : null;
    }

    /** 舊版把已回覆的決策確認停成需求變更；只認已保存且通往同一需求節點的回報，不靠停止訊息文字判斷。 */
    static boolean pendingDecisionConfirmation(FlowRun flow) {
        if (flow.changeTarget == null || flow.baselineRevision == null || flow.changeAuthorized || flow.issueScopeChangeAuthorized)
            return false;
        Node node = flow.snapshot.definition().nodes().get(flow.node);
        JsonNode report = flow.receipts.get(flow.node);
        return node != null && report != null && flow.changeTarget.equals(
                systemRequirementsRoute(flow, node, report.path("route").asText("")));
    }

    /** Validate transactionally. Invalid reports cannot erase or partially replace the ledger. */
    public static String ingest(FlowRun flow, Node node, JsonNode report, String taskId) {
        if (!enabled(flow)) return null;
        if (report == null || !report.path("issue_updates").isArray() || !report.path("issue_checks").isArray()
                || !text(report, "issue_revision")) return MISSING_FIELDS;
        if (!revision(flow).equals(report.path("issue_revision").asText())) return STALE_REVISION;
        if (report.path("issue_updates").size() > 100) return "問題清單超過 100 項，不能截斷";
        Map<String, JsonNode> next = new LinkedHashMap<>(flow.issueInventory);
        Set<String> seen = new HashSet<>();
        for (JsonNode item : report.path("issue_updates")) {
            String id = item.path("id").asText();
            if (!id.matches("[A-Za-z][A-Za-z0-9_-]{0,63}") || !seen.add(id)) return "問題 ID 無效或重複：" + id;
            for (String key : List.of("description", "evidence", "scope", "reason"))
                if (!text(item, key) || item.path(key).asText().length() > 4000) return "問題 " + id + " 缺少或過長欄位：" + key;
            String scope = item.path("scope").asText();
            if (!Set.of("REPAIR", "DECISION", "EXCLUDED", "OBSERVATION").contains(scope)) return "問題範圍無效：" + id;
            if (!item.path("requirement_ids").isArray()) return "問題缺少需求對應：" + id;
            Set<String> refs = new HashSet<>();
            for (JsonNode ref : item.path("requirement_ids"))
                if (!ref.isTextual() || !ref.asText().matches("[A-Za-z][A-Za-z0-9_-]{0,63}") || !refs.add(ref.asText()))
                    return "問題需求 ID 無效或重複：" + id;
            JsonNode previous = next.get(id);
            if (previous != null && !previous.path("description").equals(item.path("description")))
                return DESCRIPTION_CHANGED + id;
            boolean authorizedChange = node.gate() == Gate.REQUIREMENTS && flow.issueScopeChangeAuthorized;
            if (previous != null && actionable(previous) && !actionable(item) && !authorizedChange)
                return "不可把未解問題降為排除／唯讀項目：" + id;
            if (previous != null && "DECISION".equals(previous.path("scope").asText()) && !"DECISION".equals(scope)
                    && !authorizedChange && (node.gate() != Gate.REQUIREMENTS || flow.supplements <= previous.path("decision_supplements").asInt()))
                return DECISION_NEEDS_REQUIREMENTS + id;
            if (previous != null && node.gate() != Gate.REQUIREMENTS
                    && !previous.path("requirement_ids").equals(item.path("requirement_ids")))
                return MAPPING_CHANGED + id;
            ObjectNode stored = item.deepCopy();
            stored.put("source_task", previous == null ? taskId : previous.path("source_task").asText());
            stored.put("source_node", previous == null ? flow.node : previous.path("source_node").asText());
            if ("DECISION".equals(scope)) stored.put("decision_supplements", previous != null && previous.has("decision_supplements")
                    ? previous.path("decision_supplements").asInt() : flow.supplements);
            next.put(id, stored);
        }
        if (next.size() > 100 || JSON.valueToTree(next).toString().length() > 96000) return "問題清單超出保存上限，禁止遺漏項目";
        String before = revision(flow);
        boolean notesOnly = notesOnly(flow.issueInventory, next);
        flow.issueInventory.clear(); flow.issueInventory.putAll(next);
        String after = revision(flow);
        if (notesOnly && !after.equals(before)) {
            flow.issueRevisionAliases.put(after, before);
            while (flow.issueRevisionAliases.size() > 50) flow.issueRevisionAliases.remove(flow.issueRevisionAliases.keySet().iterator().next());
        }
        // Bind this report to the merged version, not the model's unchecked assertion.
        ((ObjectNode) report).put("issue_revision", revision(flow));
        return null;
    }
    public static String reportReason(Node node, JsonNode report, FlowRun flow) {
        if (!enabled(flow)) return null;
        if (!hasIssueFields(report)) return "問題完整性：回報缺少問題追蹤欄位";
        if (node.gate() == Gate.REQUIREMENTS) {
            if (!Set.of("WORK", "READ_ONLY").contains(report.path("work_intent").asText()) || !text(report, "intent_evidence"))
                return "問題完整性：缺少工作意圖及使用者原意依據";
            if ("READ_ONLY".equals(report.path("work_intent").asText()) && !"question".equals(report.path("route").asText()))
                return "明確唯讀請求不得派入修改流程";
            boolean working = "WORK".equals(report.path("work_intent").asText());
            Set<String> ids = new HashSet<>(); report.path("requirements").forEach(r -> ids.add(r.path("id").asText()));
            // Historical baseline remains valid when later stages discover an issue mapped to an existing requirement.
            Collection<JsonNode> items = flow.node.equals(nodeId(flow, node)) ? flow.issueInventory.values()
                    : iterable(report.path("issue_updates"));
            for (JsonNode item : items) {
                String id = item.path("id").asText(), scope = item.path("scope").asText();
                if (working && "OBSERVATION".equals(scope)) return "工作型請求不可把問題只列為觀察：" + id;
                if (!working && actionable(item)) return "唯讀請求須保留發現，不得自行派修：" + id;
                if (working && actionable(item) && "question".equals(report.path("route").asText()))
                    return "已有待處理問題，不可當作純問答結束：" + id;
                if ("REPAIR".equals(scope) && !Set.of("service", "human").contains(report.path("route").asText())) {
                    if (item.path("requirement_ids").isEmpty()) return "問題未納入需求：" + id;
                    for (JsonNode ref : item.path("requirement_ids")) if (!ids.contains(ref.asText())) return "問題引用不存在的需求：" + id;
                }
            }
            if (flow.node.equals(nodeId(flow, node))) {
                Set<String> reported = new HashSet<>(); report.path("issue_updates").forEach(i -> reported.add(i.path("id").asText()));
                if (!reported.containsAll(flow.issueInventory.keySet())) return "需求整理遺漏已保存的問題：" + difference(flow.issueInventory.keySet(), reported);
            }
        }
        if (node.gate() == Gate.VERIFICATION)
            return verificationChecks(node, report, flow).reason();
        // 開發後部署回報服務在跑時，等交付實測才能確認的問題可留 OPEN：系統實測在這份回報之後才跑，收據交給之後的審查。
        // #1012 部署回 RUNNING、照實把等 Agent VM 實測的問題填 OPEN，就被擋下，實測永遠跑不到。審查仍要求全部 PASS。
        if (ServiceDelivery.postDevelopment(node) && "RUNNING".equals(report.path("service_status").asText()))
            return checksReason(report, flow, nodeId(flow, node));
        if (Set.of(Gate.REVIEW, Gate.SERVICE).contains(node.gate())) return checksReason(report, flow);
        return null;
    }

    /**
     * 要求此驗收節點的開發後部署節點；沒有則 null。
     * 服務節點登記的問題要實際部署後才能確認，驗收只能照實填 OPEN；部署節點又要求驗收有效，
     * 若驗收也要求全部 PASS 就會互等。#1012 因此在驗收與部署之間來回重做到上限。
     */
    static String deployAfter(FlowRun flow, String verificationNode) {
        return flow.snapshot.definition().nodes().entrySet().stream()
                .filter(e -> ServiceDelivery.postDevelopment(e.getValue())
                        && e.getValue().requires() != null && e.getValue().requires().contains(verificationNode))
                .map(Map.Entry::getKey).findFirst().orElse(null);
    }
    /**
     * 驗收可留給部署確認的項目：服務或審查節點登記的待修問題（待決項仍須當下處理）。
     * 審查排在部署之後，它登記的問題常要看部署結果才能確認；#1012 審查登記「交付網址連線失敗」，
     * 驗收無從確認只能填 OPEN，又不能交給部署，就在驗收與分流之間來回到換手上限。
     * 是否真的要部署才能確認由驗收判斷；能當下核實的照樣要求 PASS。之後的部署與審查仍要求全部 PASS，不會因此放行。
     */
    private static boolean deferrable(FlowRun flow, JsonNode item) {
        Node source = flow.snapshot.definition().nodes().get(item.path("source_node").asText());
        return "REPAIR".equals(item.path("scope").asText()) && source != null && Set.of(Gate.SERVICE, Gate.REVIEW).contains(source.gate());
    }
    private static Set<String> plannedDeploymentItems(FlowRun flow, Node verification, JsonNode issue) {
        if (verification == null || verification.plan() == null || !DeferredAcceptance.enabled(flow)
                || !"REPAIR".equals(issue.path("scope").asText())
                || PlanApproval.blockingReason(flow, verification.plan()) != null) return Set.of();
        String sourceId = issue.path("source_node").asText();
        var nodes = flow.snapshot.definition().nodes();
        Node source = nodes.get(sourceId);
        if (source == null) return Set.of();
        if (source.gate() != Gate.REQUIREMENTS) {
            String deploy = deployAfter(flow, nodeId(flow, verification));
            if (source.gate() != Gate.REPORT || deploy == null || source.routes() == null
                    || !source.routes().containsValue(deploy)
                    || nodes.values().stream().noneMatch(node -> sourceId.equals(node.blocked()))) return Set.of();
        }
        JsonNode plan = flow.receipts.get(verification.plan());
        JsonNode baseline = Traceability.baseline(flow);
        if (plan == null || baseline == null || ServiceDelivery.readiness(flow) != null) return Set.of();
        Set<String> requirements = new HashSet<>();
        issue.path("requirement_ids").forEach(id -> requirements.add(id.asText()));
        Map<String, String> owners = new HashMap<>();
        for (JsonNode requirement : baseline.path("requirements"))
            for (JsonNode item : requirement.path("acceptance_items"))
                owners.put(item.path("id").asText(), requirement.path("id").asText());
        try {
            Set<String> deferred = new LinkedHashSet<>(DeferredAcceptance.deferred(plan, flow, owners));
            deferred.removeIf(id -> !requirements.contains(owners.get(id)));
            return deferred;
        } catch (IllegalArgumentException invalidPlan) {
            return Set.of();
        }
    }

    static Set<String> deploymentItems(FlowRun flow, Node deploy) {
        Set<String> items = new LinkedHashSet<>();
        if (!enabled(flow) || !DeferredAcceptance.enabled(flow) || deploy.requires() == null) return items;
        for (String dependency : deploy.requires()) {
            Node verification = flow.snapshot.definition().nodes().get(dependency);
            JsonNode report = flow.receipts.get(dependency);
            if (verification.gate() != Gate.VERIFICATION || report == null) continue;
            for (JsonNode check : report.path("issue_checks")) {
                JsonNode issue = flow.issueInventory.get(check.path("id").asText());
                if (issue != null && !deferrable(flow, issue) && "OPEN".equals(check.path("status").asText()))
                    items.addAll(plannedDeploymentItems(flow, verification, issue));
            }
        }
        return items;
    }

    /** 已通過驗收、但有留給部署確認的 OPEN 項目：回傳要接手的部署節點，否則 null。 */
    public static String deferredDeploy(FlowRun flow, Node node, JsonNode report) {
        if (!enabled(flow) || node.gate() != Gate.VERIFICATION) return null;
        String deploy = deployAfter(flow, nodeId(flow, node));
        if (deploy == null) return null;
        for (JsonNode check : report.path("issue_checks")) {
            JsonNode item = flow.issueInventory.get(check.path("id").asText());
            if (item != null && "OPEN".equals(check.path("status").asText())
                    && (deferrable(flow, item) || !plannedDeploymentItems(flow, node, item).isEmpty())) return deploy;
        }
        return null;
    }
    private static String nodeId(FlowRun flow, Node node) {
        return flow.snapshot.definition().nodes().entrySet().stream().filter(e -> e.getValue().equals(node))
                .map(Map.Entry::getKey).findFirst().orElse("");
    }
    private static Collection<JsonNode> iterable(JsonNode items) { List<JsonNode> r = new ArrayList<>(); items.forEach(r::add); return r; }
    private static Set<String> difference(Set<String> all, Set<String> some) { Set<String> r = new TreeSet<>(all); r.removeAll(some); return r; }
    /**
     * 驗收核對的清單版本是否仍然有效：版本完全相同；或驗收之後只在清單尾端新增了不需處理的項目
     * （不是 REPAIR／DECISION），拿掉這些尾端項目後的版本正好等於驗收當時的版本。
     * #1044：QA 全部 PASS 後，審查把 LOW 提醒記成 OBSERVATION，清單版本改變，發布閘門判定「仍有未驗證項目」，按續跑也一直擋。
     * 需要處理的項目只要有新增、刪除或改動，前綴版本就對不上，照樣要求重驗。
     */
    static boolean checkedRevisionStillValid(FlowRun flow, String checked) {
        if (checked == null || checked.isBlank()) return false;
        if (validFor(flow.issueInventory, checked) || aliasedTo(flow, revision(flow), checked)) return true;
        // 負責人裁定移出範圍的項目，還原成裁定前的內容再比一次（#1055）：裁定本身不是新的待處理變動。
        Map<String, JsonNode> beforeDecisions = beforeOwnerDecisions(flow);
        return beforeDecisions != null && (validFor(beforeDecisions, checked)
                || aliasedTo(flow, Traceability.digest(JSON.valueToTree(beforeDecisions)), checked));
    }
    /** 沿著別名往回找：中間每一步都只是既有項目的說明更新。 */
    private static boolean aliasedTo(FlowRun flow, String revision, String checked) {
        String current = revision;
        for (int step = 0; step < 50 && current != null; step++) {
            current = flow.issueRevisionAliases.get(current);
            if (checked.equals(current)) return true;
        }
        return false;
    }
    /**
     * 項目集合與順序不變，改動的只有既有項目（範圍、描述、需求對應都不變）的 evidence／reason 等說明。
     * 2026-11-02 起含待修項目：#1012 分流在服務問題補一句「start job 仍在跑」，驗收就失效、部署被退回重驗。
     * 說明不改變驗收對象：改程式會換 HEAD 而使收據失效，新問題要開新 ID，部署與審查仍逐項要求 PASS。
     */
    private static boolean notesOnly(Map<String, JsonNode> before, Map<String, JsonNode> after) {
        if (!new ArrayList<>(before.keySet()).equals(new ArrayList<>(after.keySet()))) return false;
        for (var entry : after.entrySet()) {
            JsonNode previous = before.get(entry.getKey()), item = entry.getValue();
            if (previous.equals(item)) continue;
            if (!previous.path("scope").equals(item.path("scope"))
                    || !previous.path("requirement_ids").equals(item.path("requirement_ids"))
                    || !previous.path("description").equals(item.path("description"))) return false;
        }
        return true;
    }
    private static boolean validFor(Map<String, JsonNode> inventory, String checked) {
        if (Traceability.digest(JSON.valueToTree(inventory)).equals(checked)) return true;
        List<Map.Entry<String, JsonNode>> items = new ArrayList<>(inventory.entrySet());
        for (int end = items.size(); end > 0 && !actionable(items.get(end - 1).getValue()); end--) {
            Map<String, JsonNode> prefix = new LinkedHashMap<>();
            for (var item : items.subList(0, end - 1)) prefix.put(item.getKey(), item.getValue());
            if (Traceability.digest(JSON.valueToTree(prefix)).equals(checked)) return true;
        }
        return false;
    }
    private static Map<String, JsonNode> beforeOwnerDecisions(FlowRun flow) {
        Map<String, JsonNode> before = new LinkedHashMap<>(flow.issueInventory);
        boolean reverted = false;
        for (var entry : flow.issueInventory.entrySet()) {
            JsonNode decision = flow.issueEvidence.get(OWNER_DECISION + entry.getKey());
            if (decision == null || actionable(entry.getValue()) || !decision.has("previous")) continue;
            before.put(entry.getKey(), decision.get("previous"));
            reverted = true;
        }
        return reverted ? before : null;
    }

    /** issueEvidence 的鍵前綴：負責人裁定紀錄（裁定前的原項目、裁定人、時間）。 */
    static final String OWNER_DECISION = "owner-decision:";

    /**
     * 驗收負責人裁定待決問題移出本任務範圍。描述不動，保留在清單上；原項目存進 issueEvidence 供稽核與版本比對。
     * 權限、授權碼與時機由 {@link OwnerIssueDecision} 檢查。
     */
    static void resolveByOwner(FlowRun flow, String id, String user, String at) {
        JsonNode item = flow.issueInventory.get(id);
        if (item == null || !"DECISION".equals(item.path("scope").asText()))
            throw new IllegalArgumentException("問題 " + id + " 不是待決項目");
        ObjectNode record = JSON.createObjectNode();
        record.set("previous", item.deepCopy());
        record.put("user", user).put("at", at);
        ObjectNode resolved = item.deepCopy();
        resolved.put("scope", "EXCLUDED");
        resolved.remove("decision_supplements");
        String reason = "需求負責人 <@" + user + "> 於 " + at + " 裁定移出本任務範圍，保留在清單供後續任務處理。原待決理由："
                + item.path("reason").asText();
        resolved.put("reason", reason.length() > 4000 ? reason.substring(0, 4000) : reason);
        flow.issueInventory.put(id, resolved);
        flow.issueEvidence.put(OWNER_DECISION + id, record);
    }
    public static String checksReason(JsonNode report, FlowRun flow) { return checksReason(report, flow, null); }
    /** deploy 非 null 時，服務或審查節點登記的待修問題可留 OPEN，由該部署節點確認；部署回報服務在跑時同樣可留，交審查確認，審查仍要求全部 PASS。 */
    static String checksReason(JsonNode report, FlowRun flow, String deploy) {
        return checkIssues(report, flow, deploy, null).reason();
    }

    private record CheckResult(String reason, boolean unresolved) {}

    private static boolean hasIssueFields(JsonNode report) {
        return report != null && report.path("issue_updates").isArray()
                && report.path("issue_checks").isArray() && text(report, "issue_revision");
    }

    private static CheckResult verificationChecks(Node node, JsonNode report, FlowRun flow) {
        return checkIssues(report, flow, deployAfter(flow, nodeId(flow, node)), node);
    }

    /** 只對尚待解決的問題套用重驗防迴圈，格式或版本錯誤仍走原契約。 */
    static String unresolvedVerification(Node node, JsonNode report, FlowRun flow) {
        if (!enabled(flow) || !hasIssueFields(report)) return null;
        var checks = verificationChecks(node, report, flow);
        return checks.unresolved() ? checks.reason() : null;
    }

    private static CheckResult checkIssues(JsonNode report, FlowRun flow, String deploy, Node verification) {
        if (!checkedRevisionStillValid(flow, report.path("issue_revision").asText())) return new CheckResult("問題清單已變更，須重新逐項驗證", false);
        Set<String> checked = new HashSet<>();
        for (JsonNode check : report.path("issue_checks")) {
            String id = check.path("id").asText();
            JsonNode item = flow.issueInventory.get(id);
            if (item == null || !checked.add(id) || !text(check, "evidence")) return new CheckResult("問題查核 ID／證據無效：" + id, false);
            // 已移出範圍或只是觀察的項目不要求通過；查核當時它可能還是待決（#1055 負責人事後裁定排除）。
            if (!actionable(item)) continue;
            if (deploy != null && "OPEN".equals(check.path("status").asText())
                    && (deferrable(flow, item) || !plannedDeploymentItems(flow, verification, item).isEmpty()
                        || (verification == null && SandboxE2e.verifiesAfterDeploy(flow, deploy, item)))) continue;
            if (!"PASS".equals(check.path("status").asText()) || "DECISION".equals(item.path("scope").asText()))
                return new CheckResult("問題尚未解決或待必要決策：" + id, true);
        }
        Set<String> expected = new HashSet<>(); flow.issueInventory.forEach((id, i) -> { if (actionable(i)) expected.add(id); });
        if (!checked.containsAll(expected)) return new CheckResult("尚有問題未逐項驗證：" + difference(expected, checked), false);
        JsonNode baseline = Traceability.baseline(flow);
        if (baseline != null && !"service".equals(baseline.path("route").asText())) {
            Set<String> reqs = new HashSet<>(); baseline.path("requirements").forEach(r -> reqs.add(r.path("id").asText()));
            for (JsonNode item : flow.issueInventory.values()) if ("REPAIR".equals(item.path("scope").asText())) {
                if (item.path("requirement_ids").isEmpty()) return new CheckResult("問題缺少需求覆蓋：" + item.path("id").asText(), false);
                for (JsonNode ref : item.path("requirement_ids")) if (!reqs.contains(ref.asText())) return new CheckResult("問題需求已失效：" + ref.asText(), false);
            }
        }
        return new CheckResult(null, false);
    }
    public static void rememberEvidence(FlowRun flow, Node node, JsonNode report, String head) {
        if (!enabled(flow) || !Set.of(Gate.VERIFICATION, Gate.REVIEW, Gate.SERVICE).contains(node.gate())) return;
        for (JsonNode check : report.path("issue_checks")) {
            ObjectNode evidence = check.deepCopy(); evidence.put("head", Objects.toString(head, "")); evidence.put("node", flow.node);
            flow.issueEvidence.put(check.path("id").asText(), evidence);
        }
    }
    public static void inherit(FlowRun parent, FlowRun child) {
        if (!parent.issueInventory.isEmpty() && !enabled(child))
            throw new IllegalArgumentException("承接配置不支援原問題清單，禁止遺失追蹤契約");
        // decision_supplements 記的是「登記為待決時，該任務已收到幾次真人補充」。新任務的 supplements 從頭起算，
        // 沿用原任務的數字會要求真人多回覆同樣次數才放行（#1035：原值 2，負責人回覆到第三次才通過）。
        // 改以新任務目前的次數為起點：承接後仍須收到一次新的真人回覆，不沿用原任務的決定。
        parent.issueInventory.forEach((id, item) -> {
            JsonNode copy = item.deepCopy();
            if (copy instanceof ObjectNode object && object.has("decision_supplements"))
                object.put("decision_supplements", child.supplements);
            child.issueInventory.put(id, copy);
        });
        parent.issueEvidence.forEach((id, item) -> child.issueEvidence.put(id, item.deepCopy()));
        child.issueContext = parent.issueContext;
    }
    public static String completionReason(FlowRun flow) {
        if (!enabled(flow)) return null;
        if (flow.issueInventory.values().stream().noneMatch(IssueTracker::actionable)) return null;
        for (var entry : flow.receipts.entrySet()) {
            Node n = flow.snapshot.definition().nodes().get(entry.getKey());
            if (n != null && Set.of(Gate.VERIFICATION, Gate.SERVICE).contains(n.gate()) && checksReason(entry.getValue(), flow) == null) return null;
        }
        return "問題清單仍有待處理／未驗證項目，不能宣稱整體完成";
    }
    public static String summary(FlowRun flow) {
        if (!enabled(flow)) return "";
        Set<String> verified = new HashSet<>();
        flow.receipts.forEach((id, report) -> {
            Node n = flow.snapshot.definition().nodes().get(id);
            if (n != null && Set.of(Gate.VERIFICATION, Gate.SERVICE).contains(n.gate())
                    && checkedRevisionStillValid(flow, report.path("issue_revision").asText()))
                report.path("issue_checks").forEach(c -> { if ("PASS".equals(c.path("status").asText())) verified.add(c.path("id").asText()); });
        });
        Set<String> pending = new TreeSet<>();
        flow.issueInventory.forEach((id, item) -> { if (actionable(item) && !verified.contains(id)) pending.add(id); });
        long excluded = flow.issueInventory.values().stream().filter(i -> !actionable(i)).count();
        return "\n問題追蹤：共 " + flow.issueInventory.size() + " 項，本輪已驗證 " + verified.size()
                + " 項，待處理 " + pending.size() + " 項，範圍外／唯讀觀察 " + excluded + " 項。"
                + (pending.isEmpty() ? "" : "\n待處理 ID：" + pending)
                + (flow.issueContext.isBlank() ? "" : "\n" + flow.issueContext);
    }
}
