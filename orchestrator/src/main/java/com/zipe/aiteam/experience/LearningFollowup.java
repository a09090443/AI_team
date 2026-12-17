package com.zipe.aiteam.experience;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.slack.SlackNotifier;
import com.zipe.aiteam.store.AuditLog;
import com.zipe.aiteam.task.Task;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.*;
import java.util.*;
import static com.zipe.aiteam.experience.ProjectMemory.*;

/** 只處理結案後的學習工作，不建立產品任務或變更原核准。 */
final class LearningFollowup {
    private final JdbcTemplate db;
    private final ProjectMemory memory;
    private final AuditLog audit;
    final LearningEvents events;
    SlackNotifier notifier;
    LearningFollowup(JdbcTemplate db,ProjectMemory memory) {
        this.db=db;
        this.memory=memory;
        audit=new AuditLog(db);
        events=new LearningEvents(db,memory);
    }

    static boolean automatic(String job) { return job.startsWith("auto:"); }
    static String source(String job) { return job.replaceFirst("^auto:[12]:",""); }

    ObjectNode input(String job) {
        if (!automatic(job)) return JSON.createObjectNode();
        try {
            return (ObjectNode)JSON.readTree(db.queryForObject("SELECT reason FROM experience_job WHERE job=?",String.class,job));
        } catch (Exception e) { throw new IllegalStateException("補學習工作內容無效",e); }
    }

    static ObjectNode gap(String id,String topic,String evidence,String query) {
        return JSON.createObjectNode().put("id",id).put("topic",topic).put("priority","HIGH")
                .put("evidence",evidence).put("query",query);
    }

    /** 同一筆交易內核對新項目是否實際出現在可提供的檢索範圍，不寫入使用紀錄。 */
    void check(String job,Task task,FlowRun flow,MemoryPolicy policy,String proof,JsonNode review,
               JsonNode links,String summary,Map<Integer,String> approved,String excludeSession) {
        String key=project(flow.snapshot,task.slackChannel());
        var previous=input(job);
        var report=JSON.createObjectNode().put("proof",proof).put("result",summary)
                .put("round",previous.path("round").asInt(0)).put("configuration",flow.snapshot.revision());
        var pending=new LinkedHashMap<String,JsonNode>();
        for (var g:previous.path("gaps")) pending.put(g.path("id").asText(),g);
        var probes=report.putArray("checks");
        if (review==null || !review.has("gaps")) {
            pending.put("coverage",gap("coverage","獨立檢查整體成功策略","缺同版結構化覆核，依現有收據與已存經驗檢查缺項","查核成功做法"));
        } else {
            pending.remove("coverage");
            report.put("omissions",review.path("omissions").asText());
        }
        if (!proof.isEmpty()) {
            var rows=db.queryForList("""
                SELECT s.job,s.experience_id,s.review,e.content FROM experience_source s
                JOIN experience_job j ON j.job=s.job JOIN experience e ON e.id=s.experience_id
                WHERE j.task_id=? AND s.evidence=? AND e.project=? AND e.state='VERIFIED'
                ORDER BY s.job,s.experience_id
                """,task.id(),proof,key);
            boolean reuse=false;
            for (var row:rows) {
                JsonNode record,content;
                try {
                    record=JSON.readTree((String)row.get("review"));
                    content=JSON.readTree((String)row.get("content"));
                } catch (Exception e) { throw new IllegalStateException("無效的學習來源",e); }
                String id=(String)row.get("experience_id");
                String query=record.path("query").asText(content.path("title").asText());
                boolean hit=retrievable(task,policy,key,id,query);
                probes.addObject().put("id",id).put("query",query).put("hit",hit);
                String missing="lookup-"+id.substring(0,16);
                if (!hit) {
                    pending.put(missing,gap(missing,"已存經驗無法檢索",id,query));
                    continue;
                }
                pending.remove(missing);
                boolean same=record.path("reuse").asBoolean() && !links.isEmpty() && links.equals(record.path("artifacts"));
                reuse|=same;
                if (!job.equals(row.get("job"))) continue;
                for (var resolved:record.path("resolves")) {
                    String name=resolved.asText();
                    var g=pending.get(name);
                    if (g!=null && !name.startsWith("lookup-") && !name.startsWith("event-") && !name.equals("artifacts")
                            && retrievable(task,policy,key,id,g.path("query").asText())) pending.remove(name);
                }
            }
            if (reuse) pending.remove("artifacts");
            else if (!links.isEmpty()) pending.put("artifacts",gap("artifacts","跨任務產物重用尚無相符的獨立認證",
                    "已比對工具收據與 Git 物件共 "+links.size()+" 檔，覆核條件及限制","歷史產物重用與來源核對"));
        }
        events.check(task,key,excludeSession,review,approved,pending,report,(id,q)->retrievable(task,policy,key,id,q));
        if (review!=null) for (var g:review.path("gaps")) pending.put(g.path("id").asText(),g);
        if (proof.isEmpty()) pending.put("proof",gap("proof","無法重驗原始收據","停止模型呼叫","核對發布版本"));
        report.set("gaps",JSON.valueToTree(pending.values()));
        if (automatic(job)) report.set("requested",previous.path("gaps"));
        complete(job,task,policy,report);
    }

    boolean retrievable(Task task,MemoryPolicy policy,String key,String id,String query) {
        var probe=new Task("probe-"+task.id(),task.slackChannel(),"","",query);
        int length=0;
        for (var m:memory.search(probe,policy,key,terms(memory.clean(query)))) {
            length+=m.content().length()+100;
            if (length>4000) break;
            if (id.equals(m.id())) return true;
        }
        return false;
    }

    void failed(String job,Task task,MemoryPolicy p,String failure) {
        var report=input(job);
        report.put("result",failure);
        complete(job,task,p,report);
    }

    private void complete(String job,Task task,MemoryPolicy p,ObjectNode report) {
        int round=report.path("round").asInt();
        boolean open=!report.path("gaps").isEmpty();
        boolean partial=open && (report.path("proof").asText().isBlank() ||
                java.util.stream.StreamSupport.stream(report.path("gaps").spliterator(),false).allMatch(g->g.path("uncertain").asBoolean()));
        boolean retry=!partial && open && round<p.rounds() && !report.path("proof").asText().isBlank();
        String state=!open?"VERIFIED":partial?"PARTIAL":retry?"PENDING":"EXHAUSTED";
        if (retry) {
            var request=JSON.createObjectNode().put("round",round+1).put("proof",report.path("proof").asText())
                    .put("configuration",report.path("configuration").asText());
            request.set("gaps",report.path("gaps"));
            int added=db.update("""
                INSERT INTO experience_job(job,task_id,phase,project,reason)
                SELECT ?,?,'AUTO',?,? WHERE (SELECT count(*) FROM experience_job WHERE task_id=? AND phase='AUTO')<?
                ON CONFLICT DO NOTHING
                ""","auto:"+(round+1)+":"+source(job),task.id(),p.projectId(),request.toString(),task.id(),p.rounds());
            if (added!=1) state="EXHAUSTED";
        }
        report.put("status",state);
        db.update("UPDATE experience_job SET state=?,reason=?,updated=unixepoch() WHERE job=?",
                automatic(job) && (partial || state.equals("EXHAUSTED"))?"EXHAUSTED":"DONE",report.toString(),job);
        String detail="結案學習 "+state+"，補學習 "+round+"/"+p.rounds()+" 輪，待查 "+report.path("gaps").size()+" 項，工作 "+job;
        audit.record(task.id(),"system","LEARNING_CHECK",detail);
        if ((partial || state.equals("EXHAUSTED")) && notifier!=null && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() {
                    try {
                        notifier.post(SlackNotifier.Identity.SYSTEM,task.slackChannel(),task.slackThreadTs(),
                                "任務 #"+task.id()+" "+detail+"。已停止自動補學習，原交付狀態不變。");
                    } catch (RuntimeException ignored) {
                        org.slf4j.LoggerFactory.getLogger(LearningFollowup.class).warn("任務 {} 學習通知未送達",task.id());
                    }
                }
            });
        }
    }
}
