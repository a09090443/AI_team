package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.config.AiTeamProperties;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.runtime.*;
import com.zipe.aiteam.sandbox.ExecutionSandbox;
import com.zipe.aiteam.slack.InboundFiles;
import com.zipe.aiteam.store.*;
import com.zipe.aiteam.task.Task;
import com.zipe.aiteam.workspace.WorkspaceManager;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** 僅在獨立 CLI 使用。不載入應用程式、Slack、排程、發布或正式執行引擎。 */
public final class FiveQuestionReplay {
    private FiveQuestionReplay() {}
    private static final ObjectMapper JSON=new ObjectMapper();
    private static final String FLAG="--test-five=";
    record Source(Task task,FlowRun original) {}

    private static final String MODEL="[A-Za-z0-9][A-Za-z0-9._+:/ ()-]{0,159}";
    record Choice(String role,String runtime,String model,String source,String current) {}
    record Models(Choice author,Choice reviewer) {
        TeamDefinition.Snapshot apply(TeamDefinition.Snapshot base) throws Exception {
            var d=base.definition();
            ObjectNode tree=JSON.valueToTree(d);
            for (var c:List.of(author,reviewer)) {
                if (Objects.equals(c.current(),c.model())) continue;
                ((ObjectNode)tree.path("roles").path(c.role())).put("model",c.model());
                if (c==author) ((ObjectNode)tree.path("nodes").path(d.entry())).remove("model");
            }
            if (Objects.equals(author.current(),author.model()) && Objects.equals(reviewer.current(),reviewer.model())) return base;
            var updated=JSON.treeToValue(tree,TeamDefinition.class);
            TeamCatalog.validate(updated);
            return new TeamDefinition.Snapshot(TeamCatalog.revision(updated,base.repository(),base.assets()),
                    updated,base.repository(),base.assets());
        }
    }

    static Map<String,String> options(String[] args) {
        var result=new HashMap<String,String>();
        for (int i=1;i<args.length;i++) {
            String arg=args[i];
            if (!arg.matches("--preview|--questions=[Q0-5,\\-]+|--models=(recorded|current)|--(author|reviewer)="+MODEL))
                throw new IllegalArgumentException("測試參數不合法");
            var parts=arg.split("=",2);
            if (result.put(parts[0],parts.length==1?"true":parts[1])!=null)
                throw new IllegalArgumentException("重複測試參數");
        }
        QuestionReplay.parse(result.get("--questions"));
        return result;
    }

    static Models models(Connection db,Source source,TeamDefinition team,Map<String,String> opts) throws SQLException {
        var old=source.original().snapshot.definition();
        var node=team.nodes().get(team.entry());
        var reviewer=RequirementReview.policy(team).reviewer();
        String authorModel=null, reviewModel=null;
        if ("recorded".equals(opts.get("--models"))) {
            if (!opts.containsKey("--author") && old.entry()!=null) {
                try (var q=db.prepareStatement("""
                        SELECT runtime,requested_model FROM agent_execution
                        WHERE task_id=? AND node_id=? AND call_type='STAGE'
                        ORDER BY started_at DESC,execution_id DESC LIMIT 1
                        """)) {
                    q.setString(1,source.task().id());
                    q.setString(2,old.entry());
                    try (var rs=q.executeQuery()) {
                        if (rs.next() && rs.getString(2)!=null && !rs.getString(2).isBlank())
                            authorModel=rs.getString(1)+"/"+rs.getString(2);
                    }
                }
            }
            for (var entry:source.original().requirementReviews.reversed()) {
                if (entry.model()!=null && entry.model().contains("/") && source.task().id().equals(entry.task())) {
                    reviewModel=entry.model();
                    break;
                }
            }
        }
        return new Models(select(opts,"--author",node.role(),node.executionRole(team),authorModel,old),
                select(opts,"--reviewer",reviewer,team.roles().get(reviewer),reviewModel,old));
    }

    private static Choice select(Map<String,String> opts,String flag,String role,TeamDefinition.Role current,
                                 String recorded,TeamDefinition old) {
        if (opts.containsKey(flag)) return new Choice(role,current.runtime(),opts.get(flag),"override",current.model());
        if (!"recorded".equals(opts.get("--models")))
            return new Choice(role,current.runtime(),current.model(),"current",current.model());
        String source="record";
        if (recorded==null) {
            source="snapshot";
            TeamDefinition.Role previous=null;
            if (old.roles()!=null && old.nodes()!=null && old.entry()!=null) {
                var node=old.nodes().get(old.entry());
                if (flag.equals("--author") && node!=null && old.roles().containsKey(node.role()))
                    previous=node.executionRole(old);
                if (flag.equals("--reviewer") && RequirementReview.policy(old)!=null)
                    previous=old.roles().get(RequirementReview.policy(old).reviewer());
            }
            if (previous!=null && previous.model()!=null) recorded=previous.runtime()+"/"+previous.model();
        }
        String prefix=current.runtime()+"/";
        if (recorded==null || !recorded.startsWith(prefix) || recorded.equals(prefix+"default")
                || !recorded.substring(prefix.length()).matches(MODEL))
            throw new IllegalArgumentException("缺少可沿用的模型或 runtime 已變更，請指定 "+flag+"=<"+current.runtime()+" 模型> 或 --models=current");
        return new Choice(role,current.runtime(),recorded.substring(prefix.length()),source,current.model());
    }

    public static int run(String[] args) {
        if (args.length==0 || !args[0].matches("--test-five=[0-9]{1,18}")) {
            System.err.println("用法：java -jar <jar> --test-five=<任務編號> [--models=recorded|current] [--author=ID] [--reviewer=ID] [--questions=Q0-Q5] [--preview]");
            return 2;
        }
        String id=args[0].substring(FLAG.length());
        try {
            var opts=options(args);
            Path live=Path.of(required("AI_TEAM_HOME")).toRealPath();
            var current=TeamCatalog.load(Path.of(required("AI_TEAM_DEFINITION")),System::getenv);
            Source source;
            Models selected;
            try (Connection db=openSource(live)) {
                source=read(db,id);
                checkProject(source,current);
                selected=models(db,source,current.definition(),opts);
            }
            selected.apply(current);
            System.out.println(JSON.writeValueAsString(redact(JSON.valueToTree(selected))));
            var spec=opts.get("--questions");
            var policy=RequirementReview.policy(current.definition());
            System.out.println("測試順序 "+QuestionReplay.parse(spec)+" 每題修正上限 "+policy.maxRevisions()+" 審核重試上限 "+policy.maxReviewRetries());
            if (opts.containsKey("--preview")) return 0;
            Path home=Files.createTempDirectory(live,"five-test-"+id+"-",PosixFilePermissions.asFileAttribute(
                    PosixFilePermissions.fromString("rwx------")));
            System.out.println("隔離目錄 "+home);
            return execute(home,live,current,source,selected,spec);
        } catch (Exception e) {
            System.err.println("五問未完成 "+e.getClass().getSimpleName()+" "+Diagnostics.safe(e.getMessage()));
            return 2;
        }
    }

    private static String required(String key) {
        String value=System.getenv(key);
        if (value==null || value.isBlank()) throw new IllegalStateException("未設定 "+key);
        return value;
    }

    static Connection openSource(Path home) throws SQLException {
        DatabaseSettings.configure(System::getenv);
        if ("postgresql".equals(System.getenv("AI_TEAM_DB_TYPE"))) {
            var p=new Properties();
            p.setProperty("user",required("AI_TEAM_DB_USERNAME"));
            p.setProperty("password",required("AI_TEAM_DB_PASSWORD"));
            p.setProperty("readOnly","true");
            p.setProperty("options","-c default_transaction_read_only=on");
            return DriverManager.getConnection(System.getProperty("spring.datasource.url"),p);
        }
        Path file=home.resolve("ai-team.db");
        if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) throw new IllegalStateException("找不到實例資料庫");
        return DriverManager.getConnection("jdbc:sqlite:"+file.toUri()+"?mode=ro");
    }

    static Source read(Connection db,String id) throws Exception {
        try (var query=db.prepareStatement("""
                SELECT t.slack_channel,t.slack_thread_ts,t.requester_user_id,t.request_text,f.data
                FROM task t JOIN flow_run f ON f.task_id=t.id WHERE t.id=?
                """)) {
            query.setString(1,id);
            try (var rs=query.executeQuery()) {
                if (!rs.next()) throw new IllegalArgumentException("本實例查無該任務或缺少配置式快照");
                return new Source(new Task(id,rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4)),
                        JSON.readValue(rs.getString(5),FlowRun.class));
            }
        }
    }

    static void checkProject(Source source,TeamDefinition.Snapshot current) throws IOException {
        var old=source.original();
        var team=current.definition();
        if (old.dialogue || old.snapshot==null || !team.id().equals(old.snapshot.definition().id())
                || !Files.isSameFile(Path.of(current.repository()),Path.of(old.snapshot.repository())))
            throw new IllegalArgumentException("非同一專案或非配置式需求任務");
        var entry=team.nodes().get(team.entry());
        if (RequirementReview.policy(team)==null || entry.gate()!=TeamDefinition.Gate.REQUIREMENTS
                || entry.scope()!=TeamDefinition.Scope.READ_ONLY || entry.workspace() || entry.runsSystemOperations()
                || entry.kind()!=TeamDefinition.Kind.AGENT)
            throw new IllegalArgumentException("現行配置須啟用五問及不執行系統操作的唯讀需求入口");
    }

    static String checkout(Path source,Path dest,String branch) throws Exception {
        Files.createDirectory(dest);
        git(dest,"init","-q");
        String ref="refs/heads/"+branch;
        git(dest,"check-ref-format",ref);
        git(dest,"fetch","-q","--no-tags","--no-recurse-submodules",source.toUri().toASCIIString(),
                ref+":refs/remotes/origin/"+branch);
        git(dest,"checkout","-q","--detach","FETCH_HEAD");
        return git(dest,"rev-parse","HEAD");
    }

    private static String git(Path cwd,String... args) throws Exception {
        var command=new ArrayList<>(List.of("git","-c","core.hooksPath=/dev/null","-c","protocol.allow=never",
                "-c","protocol.file.allow=always","-C",cwd.toString()));
        command.addAll(List.of(args));
        var builder=new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().keySet().removeIf(k->k.startsWith("GIT_"));
        builder.environment().put("GIT_CONFIG_NOSYSTEM","1");
        builder.environment().put("GIT_CONFIG_GLOBAL","/dev/null");
        var process=builder.start();
        try {
            if (!process.waitFor(120,TimeUnit.SECONDS) || process.exitValue()!=0)
                throw new IOException("隔離專案 "+args[0]+" 失敗，請核對本機基準分支及讀取權限");
            return new String(process.getInputStream().readAllBytes(),java.nio.charset.StandardCharsets.UTF_8).trim();
        } finally { process.destroyForcibly(); }
    }

    static void attachments(Path live,Path home,Path repo,Source source) throws Exception {
        var t=source.task();
        var index=source.original().attachments;
        if (!InboundFiles.matchesReviewed(live,t.id(),t.slackChannel(),t.slackThreadTs(),index))
            throw new IOException("原單附件不完整或清冊已變更");
        if (index==null) return;
        try (var lease=InboundFiles.acquire(live,t.id(),t.slackChannel(),t.slackThreadTs(),repo,repo,index)) {
            for (var file:index.files()) {
                Path from=repo.resolve(InboundFiles.DIR).resolve(index.thread()).resolve(file.message()).resolve(file.name());
                Path to=home.resolve("slack-files").resolve(index.thread()).resolve(file.message()).resolve("files").resolve(file.name());
                Files.createDirectories(to.getParent());
                Files.copy(from,to);
            }
        }
    }

    static AnnotationConfigApplicationContext services(Path home,Path repo,TeamDefinition.Snapshot current,Path definition) throws Exception {
        var ctx=new AnnotationConfigApplicationContext();
        try {
            Map<String,Object> env=new HashMap<>();
            env.put("AI_TEAM_DEFINITION",definition.toAbsolutePath().toString());
            env.put("AI_TEAM_HOME",home.toString());
            env.put("AI_TEAM_LOGS",Files.createDirectory(home.resolve("logs")).toString());
            env.put("AI_TEAM_WORKSPACES",Files.createDirectory(home.resolve("workspaces")).toString());
            env.put("AI_TEAM_INSTANCE","test"+UUID.randomUUID().toString().substring(0,10).replace("-",""));
            if (env.putIfAbsent(current.definition().project().repositoryEnv(),repo.toString())!=null)
                throw new IllegalStateException("repositoryEnv 與隔離設定衝突");
            ctx.getEnvironment().getPropertySources().addFirst(new MapPropertySource("isolated",env));
            ctx.registerBean(SingleConnectionDataSource.class,()->new SingleConnectionDataSource(
                    "jdbc:sqlite:"+home.resolve("replay.db"),true));
            ctx.registerBean(JdbcTemplate.class,()->{
                var ds=ctx.getBean(SingleConnectionDataSource.class);
                new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(ds);
                return new JdbcTemplate(ds);
            });
            // 唯讀分析只使用剛才複製的 commit，不能再次抓遠端或移動 HEAD。
            ctx.registerBean(WorkspaceManager.class,()->new WorkspaceManager(ctx.getBean(AiTeamProperties.class)) {
                @Override public Freshness refreshOrigin(Path repository,String baseBranch) { return null; }
            });
            ctx.register(TeamCatalog.class,AiTeamProperties.class,TaskStore.class,AuditLog.class,ExecutionSandbox.class,
                    RuntimeRegistry.class,ClaudeCodeRuntime.class,CodexRuntime.class,
                    OpenCodeRuntime.class,AntigravityRuntime.class,ExecutionMetrics.class,LiveSupervisor.class,ConfiguredExecutor.class);
            ctx.refresh();
            return ctx;
        } catch (Exception e) { ctx.close(); throw e; }
    }

    private static int execute(Path home,Path live,TeamDefinition.Snapshot current,Source source,Models selected,String spec) throws Exception {
        Path repo=home.resolve("repo");
        var task=source.task();
        var report=JSON.createObjectNode().put("task",task.id()).put("started",Instant.now().toString())
                .put("originalConfiguration",source.original().snapshot.revision()).put("currentConfiguration",current.revision())
                .put("status","ERROR").put("historicalSupplements",source.original().supplements)
                .put("input","ORIGINAL_REQUEST_AND_INDEXED_ATTACHMENTS")
                .put("team",current.definition().id()).put("branch",current.definition().project().baseBranch())
                .put("attachmentCount",source.original().attachments==null?0:source.original().attachments.files().size());
        report.set("models",JSON.valueToTree(selected));
        if (source.original().supplements>0) System.out.println("本次僅用原始需求與已登錄附件，不套用後續補充。");
        try {
            report.put("head",checkout(Path.of(current.repository()),repo,current.definition().project().baseBranch()));
            attachments(live,home,repo,source);
            try (var ctx=services(home,repo,current,Path.of(required("AI_TEAM_DEFINITION")))) {
                var isolated=ctx.getBean(TeamCatalog.class).snapshot();
                if (!isolated.definition().equals(current.definition()) || !isolated.assets().equals(current.assets())
                        || !Files.isSameFile(repo,Path.of(isolated.repository()))) throw new IllegalStateException("配置異動或隔離失敗");
                isolated=selected.apply(isolated);
                var flow=new QuestionReplay(isolated,spec);
                flow.attachments=source.original().attachments;
                flow.acceptanceOwner=task.requesterUserId();
                flow.context="獨立五問測試。依原始需求與本次查證作答，不沿用正式任務的判定或操作授權。"
                        +"本機基準分支副本 "+report.path("head").asText()+"，未查詢遠端最新版本。";
                flow.activeNode=flow.node;
                flow.visits.put(flow.node,1);
                task.state(Task.State.STAGE_RUNNING);
                var store=ctx.getBean(TaskStore.class);
                store.save(task);
                store.saveFlow(task.id(),flow);
                report.put("isolatedConfiguration",isolated.revision());
                if (flow.attachments!=null && !ctx.getBean(AiTeamProperties.class).slackFiles())
                    throw new IllegalStateException("此任務需要附件，但本實例未啟用附件讀取");
                var sandbox=ctx.getBean(ExecutionSandbox.class);
                sandbox.selfTest();
                sandbox.requireReadyForCodeChanges();
                String result=flow.runQuestions(task,ctx.getBean(ConfiguredExecutor.class),store,ctx.getBean(AuditLog.class),report);
                report.put("status",result);
                System.out.println("五問結果 "+result+"，共 "+flow.requirementReviews.size()+" 筆。報告 "+home.resolve("report.json"));
                return Set.of("PASS","SELECTED_PASS").contains(result) ? 0 : 1;
            }
        } catch (Exception e) {
            report.put("error",Diagnostics.safe(e.getMessage()));
            throw e;
        } finally {
            report.put("ended",Instant.now().toString());
            JSON.writerWithDefaultPrettyPrinter().writeValue(home.resolve("report.json").toFile(),redact(report));
        }
    }

    private static JsonNode redact(JsonNode value) {
        if (value.isTextual()) return com.fasterxml.jackson.databind.node.TextNode.valueOf(Diagnostics.safe(value.asText()));
        if (value instanceof ObjectNode object) object.properties().forEach(e->e.setValue(redact(e.getValue())));
        if (value instanceof com.fasterxml.jackson.databind.node.ArrayNode array)
            for (int i=0;i<array.size();i++) array.set(i,redact(array.get(i)));
        return value;
    }

    public static JsonNode output(AgentRuntime.RuntimeResult result) {
        if (result==null || result.isError() || result.permissionDenials()!=null &&
                (!result.permissionDenials().isArray() || !result.permissionDenials().isEmpty()))
            throw new IllegalStateException("角色執行錯誤或工具權限遭拒，不能採用回覆");
        return result.structuredOutput();
    }


}
