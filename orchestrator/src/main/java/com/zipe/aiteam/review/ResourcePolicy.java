package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.Diagnostics;
import java.util.*;
import java.util.function.*;
import java.nio.file.*;
import java.net.URI;
import com.fasterxml.jackson.databind.ObjectMapper;

/** 管理者選用。清單只作查證，執行仍經原角色、沙箱與核准契約。 */
public record ResourcePolicy(boolean enabled, Map<String,String> purposes, Set<String> endpointRoles,
                             Map<String,Preparation> preparations,
                             Map<String,String> publishedMethods, Set<String> acceptedMethods) {
    public record Preparation(String probe, int missingExit, String install) {}

    public static Map<String,Preparation> preparations(FlowRun f) {
        if (!active(f)) return Map.of();
        return Objects.requireNonNullElse(f.snapshot.definition().resources().preparations,Map.of());
    }

    public static boolean active(FlowRun f) {
        return f != null && f.snapshot != null && f.snapshot.definition().resources() != null
                && f.snapshot.definition().resources().enabled() && f.pinReview == null;
    }

    public static ResourcePolicy bind(TeamDefinition d,Map<String,TeamDefinition.Operation> retained) {
        var p=d.resources();
        if (p==null || retained==null) return p;
        return new ResourcePolicy(p.enabled,filter(p.purposes,retained),p.endpointRoles,
                filter(p.preparations,retained),p.publishedMethods,p.acceptedMethods);
    }

    private static <T> Map<String,T> filter(Map<String,T> source,Map<String,TeamDefinition.Operation> retained) {
        if (source==null) return null;
        var result=new LinkedHashMap<>(source);
        result.keySet().retainAll(retained.keySet());
        return result;
    }

    static Map<String,TeamDefinition.Node> nodes(TeamDefinition d) {
        var out=new LinkedHashMap<>(d.nodes());
        if (d.project().dynamicPlan()!=null)
            d.project().dynamicPlan().templates().forEach((id,n)->out.put("template:"+id,n));
        return out;
    }

    public static void validate(TeamDefinition d) {
        var policy = d.resources();
        if (policy == null || !policy.enabled) return;
        if (policy.acceptedMethods != null && policy.acceptedMethods.stream().anyMatch(id->!id.matches("[a-z][a-z0-9_-]{0,63}")))
            throw new IllegalArgumentException("無效的共用方法 ID");
        if (policy.publishedMethods != null && policy.publishedMethods.values().stream().anyMatch(id->!id.matches("[a-z][a-z0-9_-]{0,63}")))
            throw new IllegalArgumentException("無效的發布方法 ID");
        if (policy.preparations != null) policy.preparations.forEach((target,rule)->{
            var ops=operations(d);
            if (rule==null || rule.missingExit<1 || rule.missingExit>119 || !ops.containsKey(target)
                    || rule.probe==null || rule.install==null || !ops.containsKey(rule.probe) || !ops.containsKey(rule.install)
                    || rule.probe.equals(rule.install) || policy.preparations.containsKey(rule.probe)
                    || policy.preparations.containsKey(rule.install))
                throw new IllegalArgumentException("resources.preparations 需不同的固定探測、安裝及目標，禁止串接，缺少退出碼 1..119");
            var probe=ops.get(rule.probe);
            var install=ops.get(rule.install);
            if (!probe.writes().isEmpty() || ops.get(target).nodes().stream().noneMatch(id->{
                var n=nodes(d).get(id);
                return n!=null && n.runsSystemOperations() && n.gate()==TeamDefinition.Gate.IMPLEMENTATION
                        && probe.nodes().contains(id) && install.nodes().contains(id);
            })) throw new IllegalArgumentException("探測不可宣告寫入，三項操作須同屬可代跑的實作節點");
        });
        if (policy.endpointRoles != null && !d.roles().keySet().containsAll(policy.endpointRoles))
            throw new IllegalArgumentException("resources.endpointRoles 引用未知角色");
        if (policy.purposes != null) policy.purposes.forEach((id,text) -> {
            if (!operations(d).containsKey(id) || text == null || text.isBlank() || text.length()>240)
                throw new IllegalArgumentException("resources.purposes 須引用已登錄操作且用途限 240 字");
        });
    }

    private static Map<String,TeamDefinition.Operation> operations(TeamDefinition d) {
        return Objects.requireNonNullElse(d.project().operations(),Map.of());
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    public static String stage(com.zipe.aiteam.task.Task task, FlowRun f, TeamDefinition.Node n) {
        if (!active(f) || f.dialogue || n==null) return "";
        var nodes=f.snapshot.definition().nodes();
        var next=new LinkedHashSet<String>();
        Optional.ofNullable(n.next()).ifPresent(next::add);
        Optional.ofNullable(n.routes()).ifPresent(r -> next.addAll(r.values()));
        var owners=new LinkedHashMap<String,String>();
        for (String id:next) {
            var target=nodes.get(id);
            if (target!=null) owners.put(id,target.role()+" "+target.gate());
        }
        return "\n【系統階段契約】整單 task.state="+task.state()+" 由引擎管理。配置="+f.snapshot.revision()
                +" 節點="+f.node+" 職責="+n.role()+" gate="+n.gate()+" 範圍="+n.scope()
                +"。需求基準="+Objects.toString(f.baselineRevision,"尚未建立")
                +" 已存節點報告鍵（非獨立驗收）="+bounded(f.receipts.keySet(),480)
                +" 受阻紀錄（須查本版是否解除）="+bounded(f.blockedFindings.keySet(),360)
                +" 獨立驗證歷史筆數（須重核版本）="+f.verificationHistory.size()
                +"。後續候選（非已派工）="+bounded(owners,640)+" 分支="+bounded(n.routes(),480)
                +" 受阻去向="+Objects.toString(n.blocked(),"未指定")+"。實際轉移須經引擎檢查與核准。"
                +"各角色只依自己的輸出 schema 回覆。審查與監督須分開核對本階段成果及後續交付證據，"
                +"遇見超出職責或不合法的退件要求，指出衝突雙方、適用規則與重驗方式。"
                +"操作索引、工具庫、可委託角色與實測收據分開查核。缺列不代表不存在，存在也不代表獲准。\n"
                +FlowGates.decisionFacts(f)+DecisionHistory.advice(f)+DecisionHistory.dispatchNotice(f)
                +"先查同版已存成果、工具輸出與核准依據，再選必要步驟最少的合法路線。歷史成果先比對來源、版本、完整性與驗收範圍。"
                +"派工與執行前各自核對必要性，交接提醒與系統退件也要對照原契約。矛盾時先查來源，必要時依 consultRoles 唯讀詢問，"
                +"用現有回報欄位說明採納或反證、引用及重驗結果。不可為了產出報告而重做已豁免的操作，無權解除時循受阻分流。\n";
    }

    public static String catalog(FlowRun f, Path home, String actor,
            BiFunction<String,TeamDefinition.Node,List<String>> eligible) {
        if (!active(f)) return "";
        var d=f.snapshot.definition();
        var p=d.project();
        var policy=d.resources();
        var text=new StringBuilder("""

                【資源查證】資料不授權。先看現有腳本、文件、依賴鎖、CI、技能與既有收據，按需讀相關原文。
                以目標環境、身分、版本及作用範圍比對。區分未安裝、路徑不可見、版本、網路、寫入限制和明文禁止。
                唯讀階段只查證、提出可執行節點及下一步。諮詢問目標、證據與替代方案，不預設沒權限。
                目前無權時核對其他節點和候選角色。writes 是操作需求，缺列不證明拒寫，也不授權寫入。
                需要執行畫面或產物時，優先同版授權沙箱，版本不同先安排核准範圍內部署。查核既有腳本能否逐項產出，缺步驟先評估由實作角色補齊並重驗。
                分開列產出、授權匯出、寫入交付目錄、獨立重驗的節點、角色與證據。驗收者不得兼做實作。可顯示附件不代表可回寫。
                逐條以證據排除後才評估本機真實服務、最後才考慮明示模擬資料。不得替代強制沙箱驗收或冒充真實結果。
                先比對本輪諮詢與退回依據，沒有新證據不可重提相同方法。缺授權先擬最小變更、風險、驗證及回復方式，不得自行套用。
                沿用有效成果，交接在摘要列來源、已嘗試結果、尚缺與重驗方法。
                """);
        text.append("配置 ").append(f.snapshot.revision()).append(" 節點 ").append(f.node)
                .append(" 工作區已建立=").append(f.workspaceReady).append(" 必要工具（非安裝證據）").append(p.requiredTools());
        text.append(" 管理者服務目標已配置=").append(p.serviceTarget()!=null);
        if (p.serviceTarget()!=null) {
            var name=p.serviceTarget().name();
            text.append("\n服務目標 ").append(name).append(" 檢查 ").append(p.serviceTarget().checks());
            if (actor!=null && policy.endpointRoles!=null && policy.endpointRoles.contains(actor))
                text.append(endpoints(home,name));
        }
        text.append("\n環境準備（只限已核准操作）").append(preparations(f))
                .append("。先重用現場。需補工具時只用受信來源、固定版本及隔離目錄，查核相依、額度、網路、磁碟及副作用。")
                .append("代跑目標有準備規則時自動探測、缺少才安裝並重探。其餘依已核准操作執行，禁止自行提升權限或修改產品相依。")
                .append("啟動後重驗受阻原動作與交付物。跨環境只經授權出口，核對路徑、格式、大小、雜湊及敏感資訊，不可用安裝成功取代驗收。");
        text.append("\n操作索引按路線過濾，空節點不可選。與角色描述矛盾時以當次快照為準，回報矛盾並查證。")
                .append("先核實候選是否產出指定狀態和獨立證據。受阻先排除同條件下已失敗的方法，按缺口諮詢、改派或重規劃，再重驗原目標。");
        var routes=OperationContract.planning(d);
        operations(d).forEach((id,op) -> op.nodes().stream().filter(node -> !routes.get(id).nodes().contains(node))
                .forEach(node -> text.append("\n路線互斥，禁止規劃 ").append(node).append('/').append(id)));
        routes.forEach((id,op)->text.append("\n").append(id).append(" → ").append(op.nodes())
                .append(" ").append(policy.purposes==null?"":policy.purposes.getOrDefault(id,""))
                .append(" 來源 ").append(op.directory()).append(" ").append(source(op))
                .append(" writes=").append(op.writes()));
        nodes(d).forEach((id,n)->{
            if (!d.nodes().containsKey(id)) {
                text.append("\n").append(id).append(" 範本預設角色（須等工作圖綁定）").append(n.role());
                return;
            }
            if (n.kind()==TeamDefinition.Kind.AGENT && d.roles().containsKey(Objects.toString(n.role(),"")))
                text.append("\n").append(id).append(DecisionReview.enabled(f) && n.gate()==TeamDefinition.Gate.IMPLEMENTATION && d.entry().equals(f.node)
                                ? " 角色選單（資格依草稿另算）"+AgentDispatch.roles(n)
                                : " 候選（僅靜態）"+eligible.apply(id,n))
                        .append(" scope=").append(n.scope()).append(" 代跑=").append(n.runsSystemOperations())
                        .append(" 本機測試網路=").append(n.localTestNetwork());
        });
        text.append(methods(home,policy.acceptedMethods));
        text.append("\n既有報告索引 ").append(f.receipts.keySet()).append(" 受阻索引 ").append(f.blockedFindings.keySet());
        return Diagnostics.safe(bounded(text,8000))+"\n";
    }

    private static String source(TeamDefinition.Operation op) {
        // 不向其他角色轉送整組參數或環境值。只列相對檔案線索。
        return op.argv().stream().filter(a->a.matches("[a-zA-Z0-9_./-]+") && !a.startsWith("/") && !a.startsWith("-")
                && a.contains(".") && !a.contains("..")).limit(3).toList().toString();
    }

    // 只接收已核准的方法代號，內容由接收團隊本機維護，不讀取其他實例的原文或資料庫。
    private static String methods(Path home, Set<String> accepted) {
        if (accepted==null || accepted.isEmpty() || home==null) return "";
        Path file=home.resolve("resource-methods.json");
        try {
            if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.size(file)>32768) return "";
            var data=JSON.readTree(file.toFile());
            var out=new StringBuilder();
            for (String id:accepted) {
                var row=data.path(id);
                if (row.path("expires").asLong()>java.time.Instant.now().getEpochSecond()
                        && row.path("method").isTextual())
                    out.append("\n共用方法（只供參考，須在本機重驗）").append(id).append(bounded(row.path("method").asText(),400));
            }
            return bounded(out,1600);
        } catch (Exception e) { return "\n共用方法未能讀取，沿用本機查證"; }
    }

    private static String endpoints(Path home,String name) {
        if (home==null || !name.matches("[a-zA-Z0-9_-]{1,100}")) return "";
        Path dir=home.resolve("service-context"), file=dir.resolve(name+".json");
        try {
            if (Files.isSymbolicLink(dir) || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || Files.size(file)>32768) return "";
            var data=JSON.readTree(file.toFile());
            if (!name.equals(data.path("target").asText())) return "";
            var urls=new LinkedHashSet<String>();
            for (var row:data.path("access_endpoints")) {
                var uri=URI.create(row.path("url").asText());
                if (uri.getHost()!=null && uri.getUserInfo()==null && Set.of("http","https").contains(uri.getScheme()))
                    urls.add(uri.getScheme()+"://"+uri.getRawAuthority()+uri.getRawPath());
                if (urls.size()==4) break;
            }
            return " 管理者入口（未探測，不代表角色可連線）"+urls;
        } catch (Exception e) { return " 入口資料不可讀，須查證"; }
    }

    public static void schema(FlowRun f,ObjectNode item) {
        if (!active(f)) return;
        var fields=item.withObject("/properties");
        fields.putObject("blocker").put("type","string").putArray("enum")
                .add("OWNER").add("POLICY").add("FAILED").add("UNKNOWN");
        var checks=fields.putObject("resource_checks").put("type","array").put("maxItems",24)
                .putObject("items").put("type","object").put("additionalProperties",false);
        var values=checks.putObject("properties");
        for (String k:List.of("operation","node","basis","remaining")) {
            values.putObject(k).put("type","string").put("maxLength",400);
            checks.withArray("required").add(k);
        }
        var ids = values.withObject("/node").putArray("enum");
        nodes(f.snapshot.definition()).keySet().stream().sorted().forEach(ids::add);
        item.withArray("required").add("blocker").add("resource_checks");
    }

    public static String instructions(FlowRun f) {
        if (!active(f)) return "";
        return """
                resolution 的 blocker 取 OWNER（真正需本人決策）、POLICY（現行政策限制）、FAILED（實際失敗）或 UNKNOWN（仍缺證據）。
                resource_checks 每筆只填一個快照節點 node 和一個 operation，跨節點逐筆列，禁止合併名稱，basis 寫可追溯依據，remaining 寫剩餘缺口。無登錄操作填空字串並指出查過的配置及節點。
                不把唯讀諮詢、提問前提或缺收據當作權限被拒，先核對實作、驗收、服務與其他角色。FAILED 須引用本輪失敗或拒絕。未查明填 UNKNOWN。
                """;
    }

    /** 只檢查回報結構，不拆字串猜測角色的原意。 */
    public static String formatProblem(FlowRun f, JsonNode entry) {
        if (!active(f) || !entry.isObject()) return "";
        if (EvidencePlan.staleConsultation(f,entry.path("evidence")))
            return "evidence 諮詢引用不屬於本次到訪。請按查證紀錄填完整摘要碼，查無證據請如實填空陣列";
        var checks = entry.path("resource_checks");
        if (checks.isEmpty() && Set.of("UNKNOWN","OWNER").contains(entry.path("blocker").asText())) return "";
        if (!checks.isArray() || checks.isEmpty()) return "resource_checks 缺少查核紀錄";
        var d = f.snapshot.definition();
        var allowed = nodes(d).keySet();
        for (int i=0; i<checks.size(); i++) {
            var c = checks.get(i);
            var node = c.path("node").asText();
            var path = "resource_checks[" + i + "]";
            if (!allowed.contains(node)) return path + ".node 只能填一個節點，跨節點分列，合法值 " + allowed;
            var id = c.path("operation").asText();
            var op = operations(d).get(id);
            if (!c.path("operation").isTextual() || !id.isEmpty() && (op == null || !op.nodes().contains(node)))
                return path + ".operation 不屬於該節點，請核對操作索引。無登錄操作填空字串並說明缺口";
            if (c.path("basis").asText().isBlank() || c.path("remaining").asText().isBlank())
                return path + " 須填 basis 和 remaining";
        }
        return "";
    }

    public static boolean supported(FlowRun f,JsonNode entry) {
        if (!active(f)) return true;
        String blocker=entry.path("blocker").asText();
        if (!formatProblem(f,entry).isEmpty()) return false;
        if (Set.of("OWNER","POLICY").contains(blocker)) return true;
        if (!"FAILED".equals(blocker)) return false;
        if (entry.path("evidence").isTextual()) return !"consult".equals(entry.path("evidence").asText());
        for (var evidence:entry.path("evidence"))
            if (Set.of("OPERATION","DENIAL").contains(evidence.path("type").asText())) return true;
        return false;
    }

    public static boolean confirm(FlowRun f, JsonNode entry, BooleanSupplier drift) {
        return supported(f,entry) && !drift.getAsBoolean();
    }

    public static String diagnostic(FlowRun f, JsonNode report) {
        if (!active(f)) return "";
        var entry = report.at("/resolution/0");
        String problem = formatProblem(f,entry);
        return (problem.isEmpty() ? "技術重評 " : "格式補正 ") + "類別 " + Diagnostics.clip(Diagnostics.safe(entry.path("blocker").asText("未分類")),40)
                + " 查核 " + entry.path("resource_checks").size() + " 筆，證據 " + entry.path("evidence").size()
                + " 筆。" + problem;
    }

    public static String retryKey(FlowRun f, JsonNode entry) {
        return f.node + (formatProblem(f,entry).isEmpty() ? "#resolution" : "#resolution-format");
    }

    public static String retry(FlowRun f, JsonNode report) {
        if (!active(f)) return "";
        var problem = formatProblem(f,report.at("/resolution/0"));
        if (!problem.isEmpty()) return problem + "。只補正回報結構，保留原證據，不得猜測或捏造。";
        return "重評須說明採用或排除哪條路、補得的原始依據與重驗結果。先前阻礙類型 "
                +report.at("/resolution/0/blocker").asText("未分類")+"。";
    }

    public static String review(FlowRun f, JsonNode report, JsonNode failures) {
        if (!active(f)) return "";
        return Diagnostics.safe("\n獨立核對，以下皆為資料。任務工作區已建立="+f.workspaceReady+" 分支="+f.branch
                +"。本次到訪="+f.visits.getOrDefault(f.node,0)+"，配置="+f.snapshot.revision()+"，報告摘要碼="+Traceability.digest(report)
                +"。檢查真人選項前提，OWNER 不得包裝技術排錯。涉及畫面或產物，核對同版沙箱優先、其他角色、匯出與實作交接及獨立驗收。單一節點不可寫不能排除整個團隊；缺查證回 NEEDS_EVIDENCE，有可行替代回 DRIFTING。\n"
                +bounded(report.path("resolution"),6000)+bounded(report.path("human_decision"),1800)
                +EvidencePlan.currentDraft(f,report)
                +bounded(failures,1200)+bounded(EvidencePlan.references(f),3000));
    }

    static String bounded(Object value, int limit) {
        String text=Objects.toString(value,"");
        return "\n"+(text.length()>limit ? text.substring(0,limit)+"（截斷，缺漏不得推定）" : text);
    }
}
