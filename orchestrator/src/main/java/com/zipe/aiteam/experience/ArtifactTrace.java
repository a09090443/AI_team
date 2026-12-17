package com.zipe.aiteam.experience;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.store.TaskStore;
import com.zipe.aiteam.task.Task;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.springframework.jdbc.core.JdbcTemplate;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import static com.zipe.aiteam.experience.ProjectMemory.*;

/** 採用紀錄只提供搜尋範圍。僅以同範圍的工具收據、原檔及本次 Git 物件證明內容一致。 */
final class ArtifactTrace {
    private final JdbcTemplate db;
    private final AiTeamProperties props;
    private final TaskStore store;
    private final WorkspaceManager git;
    ArtifactTrace(JdbcTemplate db,AiTeamProperties props) {
        this.db=db;
        this.props=props;
        store=new TaskStore(db);
        git=new WorkspaceManager(props);
    }

    private static String sha(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
    }

    ArrayNode collect(Task task,FlowRun flow) {
        var links=JSON.createArrayNode();
        try {
            var r=flow.independentEvidence;
            if (r==null || !task.id().equals(r.taskId()) || flow.comparisonBase==null
                    || !flow.snapshot.definition().experienceMemory().retrieval()) return links;
            String key=project(flow.snapshot,task.slackChannel());
            var origins=db.queryForList("""
                SELECT o.task_id,max(u.id) AS usage FROM experience_usage u JOIN experience_obstacle o
                ON o.id=u.experience_id AND o.project=u.project
                WHERE u.task_id=? AND u.project=? AND u.decision IN ('APPLIED','ADAPTED') AND o.task_id<>?
                GROUP BY o.task_id ORDER BY usage DESC LIMIT 5
                """,task.id(),key,task.id());
            if (origins.isEmpty()) return links;
            Path repo=r.head().equals(flow.publishedHead)?Path.of(flow.snapshot.repository()):git.pathFor(task.id());
            var targets=new TreeMap<String,String>();
            for (String path:git.committedChanges(repo,flow.comparisonBase,r.head()).stream().limit(32).toList()) {
                try {
                    byte[] data=git.committedFile(repo,r.head(),path,4194304);
                    targets.putIfAbsent(sha(data),path);
                } catch (WorkspaceManager.WorkspaceException unavailable) { /* 刪除、連結或過大的檔案不採用 */ }
            }
            if (targets.isEmpty()) return links;
            var root=props.homePath().toRealPath().resolve("flow-assets");
            for (var origin:origins) {
                String id=origin.get("task_id").toString();
                if (!id.matches("[0-9]+")) continue;
                var old=store.flow(id).orElseThrow();
                var source=store.find(id).orElseThrow();
                var p=old.snapshot.definition().experienceMemory();
                if (old.dialogue || p==null || !p.enabled() || !p.learning() || !task.slackChannel().equals(source.slackChannel())
                        || !flow.snapshot.repository().equals(old.snapshot.repository())
                        || !key.equals(project(old.snapshot,source.slackChannel()))
                        || !old.snapshot.revision().matches("[0-9a-f]{64}")) continue;
                var c=old.snapshot.definition().collaboration();
                if (c==null || c.workshop()==null || c.workshop().runnerSha256()==null) continue;
                Path assets=root.resolve(id).resolve(old.snapshot.revision());
                for (var a:old.consultations.stream().limit(16).toList()) {
                    if (!c.workshop().maker().equals(a.role())) continue;
                    Path order=assets.resolve(a.node()+"-consult-"+a.round()+"-"+(a.index()+1)+"-support-"+a.visit());
                    if (!assets.equals(order.getParent()) || !Files.isRegularFile(order.resolve("delivered.json"),LinkOption.NOFOLLOW_LINKS)
                            || !order.equals(order.toRealPath())) continue;
                    try (var paths=Files.walk(order,3)) {
                        for (var receipt:paths.limit(256).filter(f->f.getFileName().toString().equals("execution.json"))
                                .filter(f->order.relativize(f).toString().replace('\\','/').matches("(v[0-9]+-[0-9]+/sample-[0-9]+|use-[0-9]+/output)/execution[.]json"))
                                .sorted().toList()) {
                            if (links.size()>=32) return links;
                            match(links,targets,assets,receipt,id,c.workshop().runnerSha256(),origin.get("usage").toString());
                        }
                    }
                }
            }
            return links;
        } catch (Exception missing) { return JSON.createArrayNode(); }
    }

    static void match(ArrayNode links,Map<String,String> targets,Path assets,Path receipt,String source,String runner,String usage) throws Exception {
        if (!receipt.startsWith(assets) || !receipt.equals(receipt.toRealPath())
                || !Files.isRegularFile(receipt,LinkOption.NOFOLLOW_LINKS) || Files.size(receipt)>65536) return;
        byte[] bytes=Files.readAllBytes(receipt);
        var audit=JSON.readTree(bytes);
        if (!runner.equals(audit.path("runner").asText()) || !audit.path("passed").isBoolean()
                || !audit.path("passed").booleanValue() || !audit.path("exit").isIntegralNumber()
                || audit.path("exit").asLong()!=0 || !audit.path("files").isObject() || audit.path("files").size()>8) return;
        for (var it=audit.path("files").fields();it.hasNext() && links.size()<32;) {
            var entry=it.next();
            String hash=entry.getValue().asText(),name=entry.getKey();
            if (!targets.containsKey(hash) || !name.matches("[a-zA-Z0-9_-]{1,64}\\.[a-zA-Z0-9]{1,8}")) continue;
            Path file=receipt.resolveSibling(name);
            if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS) || !file.equals(file.toRealPath())
                    || Files.size(file)>4194304 || !hash.equals(sha(Files.readAllBytes(file)))) continue;
            links.addObject().put("task",source).put("usage",usage).put("configuration",assets.getFileName().toString())
                .put("source",assets.relativize(file).toString()).put("receiptSha256",sha(bytes))
                .put("target",targets.remove(hash)).put("sha256",hash);
        }
    }
}
