package com.zipe.aiteam.publish;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.flow.*;
import com.zipe.aiteam.review.RequirementReview;
import com.zipe.aiteam.workspace.WorkspaceManager;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.*;
import java.util.*;
import java.util.zip.*;

/** Administrator-defined, local-only sink. No agent-supplied destination, URL or recipient. */
public final class InternalDelivery {
    private InternalDelivery() {}
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int FILE_LIMIT = 64 * 1024 * 1024;
    private static final long TOTAL_LIMIT = 256L * 1024 * 1024;
    private static final String INTERNAL = "INTERNAL", PR = "PULL_REQUEST";
    public record Policy(boolean requireForAttachments, List<Output> artifacts,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         DeliveryPolicy deliveryPolicy) {
        public Policy(boolean requireForAttachments,List<Output> artifacts) { this(requireForAttachments,artifacts,null); }
    }
    public static final String INSPECTION_POLICY = "artifact-inspection-v1";
    public enum Inspection {
        DIGEST, ZIP_DIRECTORY;

        @com.fasterxml.jackson.annotation.JsonCreator
        public static Inspection parse(com.fasterxml.jackson.databind.JsonNode value) {
            return valueOf(value.asText());
        }
    }

    public record Output(int commandIndex, String directory, String glob,
                         @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                         Inspection inspection) {
        boolean matches(Path file) {
            return file.startsWith(Path.of(directory)) && file.getFileSystem().getPathMatcher("glob:"+glob).matches(file.getFileName());
        }
    }
    public static void register(TeamDefinition team,Map<String,String> assets) {
        if (policy(team)!=null) assets.put(INSPECTION_POLICY,"1");
    }
    public record Capture(String head, String run, Map<String,String> hashes) {}
    public record Receipt(String head, String baseline, String revision, String file, String sha256) {}

    static Policy policy(TeamDefinition d) {
        return Optional.ofNullable(d.project().autonomy()).map(TeamDefinition.Autonomy::internalDelivery).orElse(null);
    }

    public static void validate(TeamDefinition d) {
        Policy p = policy(d);
        if (p == null) return;
        if (p.deliveryPolicy()!=null) p.deliveryPolicy().validate(d,p.requireForAttachments());
        var review = RequirementReview.policy(d);
        if (d.version() < 2 || review == null || !review.sourcePlanning() || d.project().verification() == null
                || !d.project().requirePlanApproval() || p.artifacts() == null)
            throw new IllegalArgumentException("internalDelivery 需要 v2、來源規劃、計畫核准、獨立驗證及 artifacts");
        for (Output o : p.artifacts()) {
            if (o.commandIndex() < 0 || o.commandIndex() >= d.project().verification().commands().size()
                    || !safe(o.directory()) || o.glob() == null || o.glob().isBlank() || o.glob().contains("/"))
                throw new IllegalArgumentException("內部交付產物需要有效驗證指令索引、相對目錄和檔名 glob");
            FileSystems.getDefault().getPathMatcher("glob:" + o.glob());
        }
    }

    public static void protectThread(FlowRun f, Path home, com.zipe.aiteam.task.Task task) {
        Policy p = policy(f.snapshot.definition());
        f.internalOnly |= p != null && p.requireForAttachments()
                && com.zipe.aiteam.slack.InboundFiles.hasUpload(home,task.slackChannel(),task.slackThreadTs());
    }

    public static void protectAttachments(FlowRun f) {
        f.internalOnly |= protectedInput(f.snapshot.definition(),f.attachments);
    }

    public static boolean protectedInput(TeamDefinition team, com.zipe.aiteam.slack.InboundFiles.Index files) {
        Policy p = policy(team);
        return p != null && p.requireForAttachments() && files != null
                && (!files.files().isEmpty() || files.unavailable() > 0);
    }

    public static void restrict(FlowRun f, TeamDefinition.Node node, JsonNode report) {
        if (node.gate() == TeamDefinition.Gate.REQUIREMENTS && policy(f.snapshot.definition()) != null
                && report != null && (INTERNAL.equals(report.at("/source_plan/delivery").asText())
                || DeliveryPolicy.active(f) && DeliveryPolicy.problem(f,report.path("source_plan"))==null
                && DeliveryPolicy.restricted(f,report.path("source_plan")))) f.internalOnly = true;
    }

    public static void extend(FlowRun f, ObjectNode plan) {
        if (policy(f.snapshot.definition()) == null) return;
        plan.withArray("required").add("delivery");
        var routes = plan.withObject("/properties").putObject("delivery").put("type","string").putArray("enum").add(INTERNAL);
        if (DeliveryPolicy.canPlanPublic(f)) routes.add(PR);
        DeliveryPolicy.extend(f,plan);
    }

    public static String problem(FlowRun f, JsonNode plan) {
        if (policy(f.snapshot.definition()) == null) return f.internalOnly ? "缺少內部交付配置，不得轉公開" : null;
        String route = plan.path("delivery").asText();
        if (!INTERNAL.equals(route) && !(PR.equals(route) && (!f.internalOnly || DeliveryPolicy.active(f))))
            return "請依授權填寫 source_plan.delivery，內部交付不得改為公開";
        return DeliveryPolicy.problem(f,plan);
    }

    public static String notice(FlowRun f) {
        Policy p = policy(f.snapshot.definition());
        if (p == null) return "";
        return "\n【交付邊界】" + (f.internalOnly ? "已鎖定 INTERNAL，優先於所有 PR 設定。" :
                "source_plan.delivery 可選 INTERNAL 或 PULL_REQUEST。受限、禁止散布、發布授權不明或要求內部交付時選 INTERNAL，選定後不可放寬。")
                + "在 context 與計畫交代依據。INTERNAL 只在已授權的隔離環境實作、驗收及審查，通過後由系統保存內部交付包，"
                + "不推送、不開 PR、不發布網站、不外傳附件或介面細節。無須為此取得公開授權或再問發布設定。仍須查證內部用途及環境獲准。"
                + "保留已提交變更、文件、範例、測試與審查紀錄，獨立驗證產物配置=" + p.artifacts() + "。\n" + DeliveryPolicy.notice(f);
    }

    public static void requirePublicRoute(FlowRun f) {
        if (f.internalOnly || policy(f.snapshot.definition()) != null &&
                !PR.equals(Optional.ofNullable(Traceability.baseline(f)).map(b -> b.at("/source_plan/delivery").asText()).orElse("")))
            throw new IllegalStateException("沒有可發布的需求基準，禁止推送");
    }

    public static boolean needsOutput(FlowRun f, int index) {
        return (f.internalOnly || DeliveryPolicy.active(f)) && Objects.requireNonNull(policy(f.snapshot.definition()),"缺少內部交付配置")
                .artifacts().stream().anyMatch(o -> executionIndex(f,o) == index);
    }

    private static int executionIndex(FlowRun flow, Output output) {
        int i = BrowserE2e.originalPositions(flow.snapshot.definition()).indexOf(output.commandIndex());
        if (i < 0) throw new IllegalArgumentException("交付產物指令被驗證路線排除");
        return i;
    }

    private static boolean safe(String value) {
        if (value == null || value.isBlank() || value.contains("\\") || value.contains(":")
                || value.chars().anyMatch(Character::isISOControl)) return false;
        for (String part : value.split("/",-1))
            if (part.isBlank() || part.equals(".") || part.equals("..") || part.equalsIgnoreCase(".git")
                    || part.equalsIgnoreCase(".ai-team-inbox") || part.equalsIgnoreCase(".env")) return false;
        return true;
    }

    public static Path vault(Path home) {
        return home.toAbsolutePath().normalize().getParent().resolve(".ai-team-internal");
    }

    private static Path store(Path home) throws IOException {
        return privateDirectory(privateDirectory(vault(home)).resolve(home.toAbsolutePath().normalize().getFileName()));
    }

    private static Path staging(Path run) throws IOException {
        // <instance>/verification-runs/<task>/run-*
        Path task = run.getParent();
        Path root = privateDirectory(store(task.getParent().getParent()).resolve("builds"));
        return privateDirectory(privateDirectory(root.resolve(task.getFileName())).resolve(run.getFileName()));
    }

    private static Path privateDirectory(Path path) throws IOException {
        var perms = PosixFilePermissions.fromString("rwx------");
        try { Files.createDirectory(path, PosixFilePermissions.asFileAttribute(perms)); }
        catch (FileAlreadyExistsException existing) {
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) || !Files.getPosixFilePermissions(path).equals(perms)
                    || !Files.getOwner(path).equals(Files.getOwner(path.getParent()))) throw new IOException("內部目錄權限不符");
        }
        return path;
    }

    private static String hash(byte[] bytes) throws GeneralSecurityException {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    }

    private static byte[] read(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || (int) Files.getAttribute(path,"unix:nlink") != 1
                || Files.size(path) > FILE_LIMIT) throw new IOException("交付檔案類型或大小不符");
        try (var in = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            byte[] data = in.readNBytes(FILE_LIMIT + 1);
            if (data.length > FILE_LIMIT) throw new IOException("交付檔案超限");
            return data;
        }
    }

    /** Only the fresh, independent clone is eligible. The writable tree is discarded immediately afterwards. */
    public static void capture(FlowRun f, String head, Path run, Path repo, List<VerificationPlan.Decision> decisions) throws Exception {
        if (!f.internalOnly && !DeliveryPolicy.active(f)) return;
        var hashes = new TreeMap<String,String>();
        long size = 0;
        for (Output o : policy(f.snapshot.definition()).artifacts()) {
            var decision = decisions.get(executionIndex(f,o));
            if (decision.action() == VerificationPlan.Action.SKIP) continue;
            if (decision.action() != VerificationPlan.Action.RUN || decision.sha256() == null
                    || !decision.argv().equals(f.snapshot.definition().project().verification().commands().get(o.commandIndex())))
                throw new IOException("交付產物未經本輪獨立驗證");
            var dir = repo.resolve(o.directory());
            if (!safe(o.directory()) || !dir.toRealPath().equals(dir.toAbsolutePath())) throw new IOException("產物目錄不可轉址");
            var matcher = dir.getFileSystem().getPathMatcher("glob:" + o.glob());
            Path storage = staging(run);
            int before = hashes.size();
            try (var files = Files.walk(dir, 16)) {
                var it = files.filter(p -> matcher.matches(p.getFileName())).iterator();
                while (it.hasNext()) {
                    Path path = it.next();
                    String name = repo.relativize(path).toString();
                    byte[] bytes = read(path);
                    if (!safe(name) || (size += bytes.length) > TOTAL_LIMIT || hashes.size() >= 1000)
                        throw new IOException("產物路徑或總量不符");
                    String digest = hash(bytes);
                    if (!hashes.containsValue(digest)) Files.write(storage.resolve(digest), bytes, StandardOpenOption.CREATE_NEW);
                    hashes.put(name,digest);
                }
            }
            if (before == hashes.size()) throw new IOException("缺少本輪指定的獨立建置產物");
        }
        f.internalBuild = new Capture(head, run.getFileName().toString(), hashes);
    }

    @FunctionalInterface private interface VerifiedFile {
        void accept(String name,String sha,Path path,byte[] bytes,List<Output> rules) throws Exception;
    }

    /** Always re-read the private bytes at each boundary. Both consumers use the same checks. */
    private static void visit(FlowRun flow,Path home,String task,String head,VerifiedFile visitor) throws Exception {
        Path dir=verifiedStorage(flow,home,task,head);
        if (dir==null) return;
        long total=0;
        for (var item:flow.internalBuild.hashes().entrySet()) {
            String sha=item.getValue();
            var rules=policy(flow.snapshot.definition()).artifacts().stream()
                    .filter(o -> o.matches(Path.of(item.getKey()))).toList();
            if (!safe(item.getKey()) || rules.isEmpty() || !sha.matches("[0-9a-f]{64}")) throw new IOException("產物索引無效");
            Path path=dir.resolve(sha);
            byte[] bytes=read(path);
            if ((total+=bytes.length)>TOTAL_LIMIT || !hash(bytes).equals(sha))
                throw new IOException("交付產物已變更或摘要不符");
            visitor.accept(item.getKey(),sha,path,bytes,rules);
        }
    }

    /** Derived metadata only. No shell, extraction, agent-supplied paths or access to the vault. */
    public static List<ObjectNode> inspect(FlowRun flow,Path home,String task,String head) throws Exception {
        var result=new ArrayList<ObjectNode>();
        var receipt=flow.independentEvidence;
        if (receipt==null || receipt.decisions()==null || receipt.docOnly()) return result;
        var inspector=new Inspector(flow);
        visit(flow,home,task,head,(name,sha,path,bytes,rules) -> {
            var entry=JSON.createObjectNode().put("name",name).put("sha256",sha).put("size",bytes.length);
            inspector.describe(entry,rules,path,bytes);
            result.add(entry);
        });
        return result;
    }

    private static final class Inspector {
        private final FlowRun flow;
        private int remaining=10000;
        Inspector(FlowRun flow) { this.flow=flow; }

        // Pre-contract snapshots alone retain the former limited ZIP preview.
        private boolean legacyPreview(byte[] bytes) {
            return !flow.snapshot.assets().containsKey(INSPECTION_POLICY)
                    && bytes.length>=4 && bytes[0]=='P' && bytes[1]=='K';
        }

        void describe(ObjectNode entry,List<Output> rules,Path path,byte[] bytes) throws IOException {
            boolean preview=rules.stream()
                    .allMatch(o -> o.inspection()==Inspection.ZIP_DIRECTORY
                            || o.inspection()==null && legacyPreview(bytes));
            if (!preview) return;
            try (var zip=new ZipFile(path.toFile())) {
                var names=entry.putArray("zipEntries");
                var entries=zip.entries();
                while (entries.hasMoreElements()) {
                    String member=entries.nextElement().getName();
                    if (--remaining<0 || member.length()>512 || !safe(member.replaceFirst("/$","")))
                        throw new IOException("封裝索引超限或路徑無效");
                    names.add(member);
                }
            } catch (ZipException | IllegalArgumentException invalid) {
                entry.remove("zipEntries");
                entry.put("archiveStatus","unreadable");
            }
        }
    }

    private static Path verifiedStorage(FlowRun f,Path home,String id,String head) throws IOException {
        Path dir=null;
        for (var d:Optional.ofNullable(f.independentEvidence.decisions()).orElse(List.of())) {
            if (d.action()==VerificationPlan.Action.SKIP || !needsOutput(f,d.index())) continue;
            var capture=Objects.requireNonNull(f.internalBuild,"缺少建置收據");
            Path run=Path.of(d.log()).getParent();
            if (!id.matches("[0-9]+") || d.action()!=VerificationPlan.Action.RUN || !head.equals(capture.head())
                    || !run.getFileName().toString().equals(capture.run()) || !safe(capture.run())
                    || !run.getParent().equals(home.toAbsolutePath().normalize().resolve("verification-runs").resolve(id))
                    || capture.hashes().isEmpty()) throw new IOException("建置收據非本輪");
            dir=staging(run);
        }
        return dir;
    }

    private static final class Bundle implements AutoCloseable {
        final ZipOutputStream zip;
        final StringBuilder sums = new StringBuilder();
        long size;
        Bundle(Path tmp) throws IOException { zip = new ZipOutputStream(Files.newOutputStream(tmp)); }
        void put(String name, byte[] bytes) throws Exception {
            if (!safe(name) || bytes.length > FILE_LIMIT || (size += bytes.length) > TOTAL_LIMIT)
                throw new IOException("交付包內容或容量不符");
            zip.putNextEntry(new ZipEntry(name));
            zip.write(bytes);
            zip.closeEntry();
            sums.append(hash(bytes)).append("  ").append(name).append('\n');
        }
        void json(String name, Object value) throws Exception { put(name, JSON.writerWithDefaultPrettyPrinter().writeValueAsBytes(value)); }
        public void close() throws IOException { zip.close(); }
    }

    /** Recheck the immutable local delivery before accepting it as learning evidence. */
    public static boolean verified(Path home,String id,FlowRun flow) {
        var r=flow.internalReceipt;
        if (!flow.internalOnly || r==null || r.sha256()==null || !r.sha256().matches("[a-f0-9]{64}")
                || !id.matches("[A-Za-z0-9_-]+") || !(id+"-"+r.sha256()+".zip").equals(r.file())
                || !flow.snapshot.revision().equals(r.revision()) || flow.baselineRevision==null
                || !flow.baselineRevision.equals(r.baseline())) return false;
        try {
            Path file=store(home).resolve("deliveries").resolve(r.file());
            if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)
                    || !file.toRealPath().equals(file.toAbsolutePath().normalize())) return false;
            var digest=MessageDigest.getInstance("SHA-256");
            try (var in=new DigestInputStream(Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS),digest)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            return r.sha256().equals(HexFormat.of().formatHex(digest.digest()));
        } catch (Exception unavailable) { return false; }
    }

    public static Receipt finish(Path home, String id, FlowRun f, String head, WorkspaceManager ws) throws Exception {
        if (!id.matches("[0-9]+") || !f.internalOnly || policy(f.snapshot.definition()) == null
                || f.prUrl != null || f.pullRequestSync != null || f.independentEvidence == null
                || !id.equals(f.independentEvidence.taskId()) || !head.equals(f.independentEvidence.head())
                || !DeliveryPolicy.active(f) && !INTERNAL.equals(Traceability.baseline(f).at("/source_plan/delivery").asText()))
            throw new IllegalStateException("內部交付缺少同版需求或驗證收據");
        Path root = privateDirectory(store(home).resolve("deliveries"));
        Path tmp = Files.createTempFile(root, id + "-", ".tmp", PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        try {
            String base = ws.baseSha(id);
            Path repo = ws.pathFor(id);
            var changes = ws.committedChanges(repo, base, head);
            if (changes.isEmpty() || changes.size() > 1000) throw new IOException("交付變更數量不符");
            Map<String,String> modes = new TreeMap<>();
            try (var out = new Bundle(tmp)) {
                for (String path : changes) {
                    if (!safe(path)) throw new IOException("交付路徑不符");
                    var source = ws.deliveryFile(repo,head,path,FILE_LIMIT);
                    modes.put(path,source.mode());
                    if (source.bytes() != null) out.put("source/"+path,source.bytes());
                }
                visit(f,home,id,head,(name,sha,path,bytes,rules) -> out.put("artifacts/"+name,bytes));
                out.json("manifest.json",Map.of("task",id,"head",head,"base",base,"baseline",f.baselineRevision,
                        "configuration",f.snapshot.revision(),"files",modes,"route",INTERNAL));
                out.json("test-reports/independent.json",f.independentEvidence);
                out.json("review/receipts.json",f.receipts);
                out.put("checksums.sha256",out.sums.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            if (!head.equals(ws.headSha(id)) || !ws.clean(id)) throw new IOException("交付前工作區已變更");
            var sha = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(tmp),sha)) { in.transferTo(OutputStream.nullOutputStream()); }
            String digest = HexFormat.of().formatHex(sha.digest());
            String file = id + "-" + digest + ".zip";
            Files.move(tmp,root.resolve(file),StandardCopyOption.ATOMIC_MOVE);
            return new Receipt(head,f.baselineRevision,f.snapshot.revision(),file,digest);
        } finally { Files.deleteIfExists(tmp); }
    }
}
