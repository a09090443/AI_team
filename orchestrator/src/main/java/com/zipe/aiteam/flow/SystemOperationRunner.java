package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.runtime.CommandRuns;
import com.zipe.aiteam.review.ResourcePolicy;
import com.zipe.aiteam.runtime.ResourcePreparation;
import com.zipe.aiteam.sandbox.ExecutionSandbox;
import com.zipe.aiteam.sandbox.SandboxPolicy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * 節點設了 systemOperations 時，在模型回合期間代跑配置的固定操作（2026-12-06，#1072）。
 *
 * <p>Codex 的內層 bwrap 沙箱把 Gradle 快取設成唯讀、不准綁 localhost，同一組固定操作由 Claude Code 角色跑得過
 * （只受外層 systemd 限制）。這裡讓模型只送「操作 ID」，argv、目錄與寫入範圍一律取自配置快照，
 * 由協調器以外層沙箱執行；寫入範圍只開該操作的 writes 與核准快取，比模型自己的外層政策更窄。
 *
 * <p>請求與給 client 看的結果放在工作區 {@value #QUEUE}（不提交、節點結束清掉）；
 * 可信收據寫在模型寫不到的 AI_TEAM_HOME/system-operations/&lt;task&gt;/，核對只讀那一份。
 */
public final class SystemOperationRunner implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(SystemOperationRunner.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    static final String QUEUE = ".ai-team-ops";
    static final String CLIENT = "system-op.py";
    static final int REJECTED_EXIT = 126;
    private static final Pattern ID = Pattern.compile("[0-9a-f]{32}");
    private static final long OUTPUT_LIMIT = 8_000_000;

    /** 以外層沙箱執行一個指令並回傳結束碼；逾時或輸出過大回傳非零。測試可替換。 */
    public interface Launcher {
        int run(String unit, SandboxPolicy policy, Path directory, List<String> argv, Path log, long timeoutSeconds) throws Exception;
    }
    public record Receipt(String id, String operation, List<String> argv, String directory, int exitCode,
                          String startedAt, String finishedAt, String receiptPath, String reason) {
        public CommandRuns.CommandRun asRun() { return new CommandRuns.CommandRun(String.join(" ", argv), exitCode); }
        public String auditLine(String node) {
            return "系統代跑固定操作 " + operation + "（節點 " + node + "）：" + (reason != null ? "拒絕，" + reason
                    : "exit=" + exitCode) + "；收據 " + receiptPath;
        }
    }

    private final String taskId, node, unitPrefix;
    private final Path workspace, queue, receipts;
    private final Map<String, TeamDefinition.Operation> operations;
    private final Function<TeamDefinition.Operation, SandboxPolicy> policyFor;
    private final Launcher launcher;
    private final long timeoutSeconds;
    private final Set<String> handled = new HashSet<>();
    private final List<Receipt> completed = Collections.synchronizedList(new ArrayList<>());
    private volatile boolean closed;
    private volatile String runningUnit;
    private volatile String active = "無";

    public String progress() {
        var runs = receipts();
        return "固定操作授權 ID " + operations.keySet() + "，進行中（UTC 起始）" + active
                + "；最近已結束（按時間，修復後保留先前失敗）"
                + runs.stream().skip(Math.max(0,runs.size()-12))
                    .map(r -> r.operation()+" "+r.id()+" exit="+r.exitCode()+" "+r.finishedAt()).toList();
    }
    private final Thread worker;
    private final Map<String,ResourcePolicy.Preparation> preparations;
    private final com.zipe.aiteam.review.OperationProof proof;
    private final Set<String> installed = new HashSet<>();

    SystemOperationRunner(String taskId, String node, String unitPrefix, Path workspace, Path home,
                          Map<String, TeamDefinition.Operation> operations,
                          Function<TeamDefinition.Operation, SandboxPolicy> policyFor,
                          Launcher launcher, long timeoutSeconds, boolean background) throws IOException {
        this(taskId,node,unitPrefix,workspace,home,operations,policyFor,launcher,timeoutSeconds,background,Map.of());
    }

    SystemOperationRunner(String taskId, String node, String unitPrefix, Path workspace, Path home,
                          Map<String, TeamDefinition.Operation> operations,
                          Function<TeamDefinition.Operation, SandboxPolicy> policyFor,
                          Launcher launcher, long timeoutSeconds, boolean background,
                          Map<String,ResourcePolicy.Preparation> preparations) throws IOException {
        this(taskId,node,unitPrefix,workspace,home,operations,policyFor,launcher,timeoutSeconds,background,preparations,
                com.zipe.aiteam.review.OperationProof.disabled());
    }

    private SystemOperationRunner(String taskId,String node,String unitPrefix,Path workspace,Path home,
            Map<String,TeamDefinition.Operation> operations,Function<TeamDefinition.Operation,SandboxPolicy> policyFor,
            Launcher launcher,long timeoutSeconds,boolean background,Map<String,ResourcePolicy.Preparation> preparations,
            com.zipe.aiteam.review.OperationProof proof) throws IOException {
        this.proof=proof;
        this.preparations=Map.copyOf(preparations);
        if (taskId == null || !taskId.matches("[0-9]+")) throw new IllegalArgumentException("無效任務 ID");
        this.taskId = taskId; this.node = node; this.unitPrefix = unitPrefix;
        this.workspace = workspace.toAbsolutePath().normalize();
        this.operations = Map.copyOf(operations);
        this.policyFor = policyFor; this.launcher = launcher; this.timeoutSeconds = Math.max(1, timeoutSeconds);
        this.queue = this.workspace.resolve(QUEUE);
        this.receipts = home.resolve("system-operations").resolve(taskId).toAbsolutePath().normalize();
        Files.createDirectories(receipts);
        if (Files.isSymbolicLink(queue)) throw new IllegalStateException("系統操作佇列是 symlink，拒絕代跑：" + queue);
        clean(queue);
        Files.createDirectories(queue);
        heartbeat();
        this.worker = background ? Thread.ofVirtual().name("system-op-" + taskId).start(this::loop) : null;
    }

    /** 啟動代跑：把 client 寫到 AI_TEAM_HOME 下（模型可讀、不可寫），工作區準備佇列。 */
    static SystemOperationRunner start(String taskId, String node, String unitPrefix, Path workspace, Path home,
                                       Map<String, TeamDefinition.Operation> operations,
                                       Function<TeamDefinition.Operation, SandboxPolicy> policyFor,
                                       Launcher launcher, long timeoutSeconds) throws IOException {
        return start(taskId,node,unitPrefix,workspace,home,operations,policyFor,launcher,timeoutSeconds,Map.of());
    }

    static SystemOperationRunner start(String taskId, String node, String unitPrefix, Path workspace, Path home,
                                       Map<String, TeamDefinition.Operation> operations,
                                       Function<TeamDefinition.Operation, SandboxPolicy> policyFor,
                                       Launcher launcher, long timeoutSeconds, Map<String,ResourcePolicy.Preparation> preparations) throws IOException {
        return start(taskId,node,unitPrefix,workspace,home,operations,policyFor,launcher,timeoutSeconds,preparations,
                com.zipe.aiteam.review.OperationProof.disabled());
    }

    static SystemOperationRunner start(String taskId, String node, String unitPrefix, Path workspace, Path home,
            Map<String, TeamDefinition.Operation> operations, Function<TeamDefinition.Operation,SandboxPolicy> policyFor,
            Launcher launcher, long timeoutSeconds, Map<String,ResourcePolicy.Preparation> preparations,
            com.zipe.aiteam.review.OperationProof proof) throws IOException {
        installClient(home);
        return new SystemOperationRunner(taskId,node,unitPrefix,workspace,home,operations,policyFor,launcher,
                timeoutSeconds,true,preparations,proof);
    }

    /** client 的固定位置；提示與 Claude Code 工具樣式都用這個絕對路徑。 */
    static Path clientPath(Path home) { return home.resolve("system-operations").resolve(CLIENT).toAbsolutePath().normalize(); }
    static List<String> clientCommand(Path home, String operation) {
        return List.of("python3", clientPath(home).toString(), "run", operation);
    }
    /** Claude Code 的 --allowedTools 樣式：只放行這支 client 的 run 子命令。 */
    static String clientToolPattern(Path home) { return "Bash(python3 " + clientPath(home) + " run *)"; }

    static void installClient(Path home) throws IOException {
        Path target = clientPath(home);
        Files.createDirectories(target.getParent());
        if (Files.isSymbolicLink(target.getParent()) || Files.isSymbolicLink(target))
            throw new IllegalStateException("系統操作 client 路徑含 symlink：" + target);
        byte[] content = resource(CLIENT);
        if (Files.exists(target) && Arrays.equals(Files.readAllBytes(target), content)) return;
        Path temporary = Files.createTempFile(target.getParent(), ".client-", ".py");
        Files.write(temporary, content);
        Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static byte[] resource(String name) throws IOException {
        try (InputStream in = SystemOperationRunner.class.getResourceAsStream("/system-operations/" + name)) {
            return Objects.requireNonNull(in, "JAR 缺少系統操作資源：" + name).readAllBytes();
        }
    }

    /** 本次模型回合中已完成（含拒絕）的代跑，依完成順序。 */
    public List<Receipt> receipts() { synchronized (completed) { return List.copyOf(completed); } }

    private void loop() {
        // pollOnce 會同步等待整批操作；心跳只表示代跑器存活，不能當成操作成功收據。
        try (var pulse = Executors.newSingleThreadScheduledExecutor(
                Thread.ofVirtual().name("system-op-heartbeat-" + taskId).factory())) {
            pulse.scheduleWithFixedDelay(() -> {
                try { heartbeat(); }
                catch (Exception e) { log.warn("任務 {} 系統操作心跳更新失敗：{}", taskId, e.toString()); }
            }, 1, 1, TimeUnit.SECONDS);
            while (!closed) {
                try { pollOnce(); }
                catch (Exception e) { log.warn("任務 {} 系統操作代跑輪詢失敗：{}", taskId, e.toString()); }
                try { Thread.sleep(1000); } catch (InterruptedException e) { return; }
            }
        }
    }

    private void heartbeat() throws IOException {
        if (closed) return;
        Path beat = queue.resolve("runner-heartbeat");
        if (Files.isSymbolicLink(beat)) Files.delete(beat);
        Files.writeString(beat, Instant.now().toString(), StandardOpenOption.CREATE,
                StandardOpenOption.TRUNCATE_EXISTING, LinkOption.NOFOLLOW_LINKS);
    }

    /** 處理佇列中尚未處理的請求，一次一個、依建立時間先後。測試直接呼叫。 */
    void pollOnce() throws IOException {
        if (!Files.isDirectory(queue, LinkOption.NOFOLLOW_LINKS)) return;
        List<Path> requests;
        try (var files = Files.list(queue)) {
            requests = files.filter(p -> p.getFileName().toString().endsWith(".request.json")).sorted().toList();
        }
        record Pending(Path file, String id, long created) {}
        List<Pending> ordered = new ArrayList<>();
        for (Path file : requests) {
            String id = file.getFileName().toString().replace(".request.json", "");
            if (!ID.matcher(id).matches() || handled.contains(id)) continue;
            long created = Long.MAX_VALUE;
            try { created = JSON.readTree(file.toFile()).path("created").asLong(Long.MAX_VALUE); } catch (Exception ignored) {}
            ordered.add(new Pending(file, id, created));
        }
        ordered.sort(Comparator.comparingLong(Pending::created).thenComparing(Pending::id));
        for (Pending p : ordered) {
            if (closed) return;
            handled.add(p.id());
            handle(p.file(), p.id());
        }
    }

    /** 只供已授權的獨立補證使用，沒有背景佇列、模型指令或額外準備步驟。 */
    static Receipt recheck(String task,String node,String prefix,Path cwd,Path home,String key,TeamDefinition.Operation op,
                           SandboxPolicy policy, Launcher launcher,long timeout,com.zipe.aiteam.review.OperationProof proof) throws IOException {
        if (!op.isolatedBuild()) throw new IllegalArgumentException("獨立補證須隔離執行");
        try (var runner=new SystemOperationRunner(task,node,prefix,cwd,home,Map.of(key,op),
                ignored->policy,launcher,timeout,false,Map.of(),proof)) {
            runner.run(UUID.randomUUID().toString().replace("-",""),key,op);
            return runner.receipts().getFirst();
        }
    }

    /**
     * 完工核對前依最終來源補跑過期收據：只接受呼叫端已授權的操作，依序經資源準備後執行，不開背景佇列。
     * 與 recheck 不同，不要求隔離建置；寫入範圍仍受 policyFor 的 writes 限制。
     */
    static List<Receipt> refresh(String task,String node,String prefix,Path cwd,Path home,
                                 Map<String,TeamDefinition.Operation> operations,List<String> targets,
                                 Function<TeamDefinition.Operation,SandboxPolicy> policyFor,Launcher launcher,long timeout,
                                 Map<String,ResourcePolicy.Preparation> preparations,
                                 com.zipe.aiteam.review.OperationProof proof) throws IOException {
        if (!operations.keySet().containsAll(targets)) throw new IllegalArgumentException("補跑操作超出授權");
        try (var runner=new SystemOperationRunner(task,node,prefix,cwd,home,operations,policyFor,launcher,timeout,
                false,preparations,proof)) {
            for (String key:targets) {
                String id=UUID.randomUUID().toString().replace("-","");
                String reason=runner.prepare(null,key);
                if (reason!=null) runner.finish(id,key,List.of(),".",REJECTED_EXIT,null,null,null,reason);
                else runner.run(id,key,operations.get(key));
            }
            return runner.receipts();
        }
    }

    private void handle(Path file, String id) throws IOException {
        String reason = null; JsonNode request = null;
        if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 2048)
            reason = "請求檔不是一般小檔案";
        else {
            try { request = JSON.readTree(file.toFile()); } catch (Exception e) { reason = "請求不是有效 JSON"; }
        }
        String operation = request == null ? null : request.path("operation").asText(null);
        if (reason == null && (!id.equals(request.path("id").asText()) || !taskId.equals(request.path("task").asText())))
            reason = "請求的編號或任務不符";
        TeamDefinition.Operation op = operation == null ? null : operations.get(operation);
        if (reason == null && op == null) reason = "本節點沒有配置操作 " + operation + "；只能代跑本節點操作契約列出的 ID";
        reason = prepare(reason,operation);
        if (reason != null) { finish(id, operation == null ? "unknown" : operation, List.of(), ".", REJECTED_EXIT, null, null, null, reason); return; }
        run(id, operation, op);
    }

    private String prepare(String rejection, String target) throws IOException {
        if (rejection!=null) return rejection;
        return ResourcePreparation.check(preparations.get(target), operations.keySet(), installed, operation -> {
            String id=UUID.randomUUID().toString().replace("-","");
            run(id,operation,operations.get(operation));
            return completed.getLast();
        }, () -> closed);
    }

    private void run(String id, String operation, TeamDefinition.Operation op) throws IOException {
        Path log = receipts.resolve(id + ".log");
        String started = Instant.now().toString();
        int exit;
        String reason = null;
        try {
            Path directory = OperationContract.resolve(workspace, op.directory());
            List<String> argv = op.argv();
            SandboxPolicy policy = policyFor.apply(op);
            if (op.isolatedBuild()) {
                Path root = workspace.toRealPath();
                for (String write : op.writes()) OperationContract.resolve(root, write);
                // 私有 /tmp 由 systemd 管理，不把原工作區或其上層當成可寫快取。
                var caches = policy.writablePaths().stream().filter(p -> !p.startsWith(root) && !root.startsWith(p)).toList();
                policy = new SandboxPolicy(caches, policy.readOnlyPins(), policy.memoryMaxMb(),
                        policy.cpuQuotaPct(), policy.tasksMax(), policy.localTestNetwork());
                argv = new ArrayList<>(List.of("python3", "-I", "-B", "-c",
                        new String(resource("isolated-build.py"), StandardCharsets.UTF_8),
                        root.toString(), JSON.writeValueAsString(op.writes())));
                argv.addAll(op.argv());
            } else {
                for (String write : op.writes()) Files.createDirectories(OperationContract.resolve(workspace, write));
            }
            String unit = unitPrefix + taskId + "-op-" + UUID.randomUUID();
            proof.begin(id,operation);
            runningUnit = unit;
            active = operation + " " + id + " " + started;
            exit = launcher.run(unit, policy, directory, argv, log, timeoutSeconds);
        } catch (Exception e) {
            exit = 125;
            reason = "系統無法準備或啟動此操作：" + e.getClass().getSimpleName() + (e.getMessage() == null ? "" : "：" + e.getMessage());
            Files.writeString(log, reason + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } finally {
            runningUnit = null;
            active = "無";
        }
        if (closed && reason == null) reason = "節點已結束，操作被停止";
        finish(id, operation, op.argv(), op.directory(), exit, log, started, Instant.now().toString(), reason);
    }

    private void finish(String id, String operation, List<String> argv, String directory, int exit, Path log,
                        String started, String finished, String reason) throws IOException {
        Path receiptFile = receipts.resolve(id + ".json");
        var receipt = JSON.createObjectNode().put("version", 1).put("id", id).put("task", taskId).put("node", node)
                .put("operation", operation).put("directory", directory).put("exit_code", exit)
                .put("started_at", started).put("finished_at", finished == null ? Instant.now().toString() : finished)
                .put("verified", reason == null);
        receipt.set("argv", JSON.valueToTree(argv));
        var view = JSON.createObjectNode().put("status", reason == null ? (exit == 0 ? "SUCCEEDED" : "FAILED") : "REJECTED")
                .put("id", id).put("operation", operation).put("exit_code", exit).put("receipt", receiptFile.toString());
        if (reason != null) { receipt.put("reason", reason); view.put("reason", reason); }
        if (log != null && Files.exists(log)) {
            receipt.put("log", log.toString());
            try { receipt.put("log_sha256", IndependentVerifier.hash(log)); }
            catch (Exception e) { throw new IOException("系統操作紀錄無法計算雜湊：" + log, e); }
        }
        proof.finish(id, receipt);
        Path temporary = Files.createTempFile(receipts, ".receipt-", ".json");
        Files.writeString(temporary, receipt.toString());
        Files.move(temporary, receiptFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        completed.add(new Receipt(id, operation, argv, directory, exit, started, receipt.path("finished_at").asText(),
                receiptFile.toString(), reason));
        if (closed) return;
        // 給 client 看的副本；可信版本是上面的收據。
        if (log != null && Files.exists(log)) copyTail(log, queue.resolve(id + ".log"));
        Path result = queue.resolve(id + ".result.json");
        Path staged = Files.createTempFile(queue, ".result-", ".json");
        Files.writeString(staged, view.toString());
        Files.move(staged, result, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    }

    private static void copyTail(Path from, Path to) throws IOException {
        long size = Files.size(from);
        try (var channel = Files.newByteChannel(from)) {
            long start = Math.max(0, size - 200_000);
            channel.position(start);
            var buffer = java.nio.ByteBuffer.allocate((int) (size - start));
            while (buffer.hasRemaining() && channel.read(buffer) > 0) {}
            if (Files.isSymbolicLink(to)) Files.delete(to);
            Files.write(to, buffer.array());
        }
    }

    /** 節點結束：停止正在跑的 unit，清掉工作區佇列。收據保留在 AI_TEAM_HOME。 */
    @Override public void close() {
        closed = true;
        String unit = runningUnit;
        if (unit != null) stopUnit(unit);
        if (worker != null) {
            worker.interrupt();
            try { worker.join(TimeUnit.SECONDS.toMillis(10)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        try { clean(queue); } catch (IOException e) { log.warn("任務 {} 清理系統操作佇列失敗：{}", taskId, e.toString()); }
    }

    private static void stopUnit(String unit) {
        try {
            Process stop = new ProcessBuilder("systemctl", "--user", "stop", unit).redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
            if (!stop.waitFor(5, TimeUnit.SECONDS)) stop.destroyForcibly();
        } catch (Exception e) {
            log.warn("停止系統操作 unit {} 失敗：{}", unit, e.toString());
        }
    }

    private static void clean(Path queue) throws IOException {
        if (Files.isSymbolicLink(queue)) { Files.delete(queue); return; }
        if (!Files.isDirectory(queue, LinkOption.NOFOLLOW_LINKS)) return;
        try (var files = Files.walk(queue)) {
            for (Path p : files.sorted(Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
        }
    }

    /** 預設啟動器：與 agent 相同的 systemd 包裝，加上時限、控制群組結束與輸出上限。 */
    static Launcher systemd(ExecutionSandbox sandbox) {
        return (unit, policy, directory, argv, log, timeoutSeconds) -> {
            List<String> command = new ArrayList<>(sandbox.wrap(unit, policy, directory, argv));
            int delimiter = command.indexOf("--");
            command.addAll(delimiter, List.of("-p", "RuntimeMaxSec=" + timeoutSeconds));
            Process process = com.zipe.aiteam.sandbox.ArgumentListTooLong.start(new ProcessBuilder(command)
                    .redirectErrorStream(true).redirectOutput(log.toFile()));
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds + 10);
            try {
                while (!process.waitFor(500, TimeUnit.MILLISECONDS)) {
                    if (System.nanoTime() >= deadline || Files.size(log) > OUTPUT_LIMIT) {
                        Files.writeString(log, "\n[系統] 操作逾時或輸出超過上限，已停止\n", StandardCharsets.UTF_8,
                                StandardOpenOption.APPEND);
                        stopUnit(unit);
                        process.waitFor(10, TimeUnit.SECONDS);
                        return 124;
                    }
                }
                return process.exitValue();
            } finally {
                if (process.isAlive()) { stopUnit(unit); process.destroyForcibly(); }
            }
        };
    }
}
