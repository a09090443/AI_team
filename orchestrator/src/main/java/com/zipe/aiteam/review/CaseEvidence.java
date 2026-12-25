package com.zipe.aiteam.review;

import com.zipe.aiteam.flow.TeamDefinition.Verification;
import com.zipe.aiteam.flow.TeamDefinition;
import com.zipe.aiteam.flow.FlowRun;
import com.zipe.aiteam.flow.BrowserE2e;
import com.zipe.aiteam.flow.VerificationPlan;
import com.zipe.aiteam.publish.InternalDelivery;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;

/** Read only new JUnit XML reports in an administrator-selected directory. Never retain XML or output text. */
public final class CaseEvidence {
    private static final String MARKER = "\n[case-index-v3]\n";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** Executor profile, not a claim about the JDK or other toolchain selected by a project. */
    public static String runner() {
        return String.join("/", "systemd-clean-clone-v1",System.getProperty("os.name"),
                System.getProperty("os.arch"),System.getProperty("java.runtime.version"));
    }

    public static final int LOG_LIMIT = 9_500_000;

    // Compact tuples keep the 10,000-case maximum inside the existing log budget.
    @com.fasterxml.jackson.annotation.JsonFormat(shape=com.fasterxml.jackson.annotation.JsonFormat.Shape.ARRAY)
    public record Sample(String classHash, String caseHash, boolean skipped) {
        public Sample { requireHashes(classHash,caseHash); }
    }
    public record Report(String xml, List<Sample> cases) {
        public Report { requireHashes(xml); cases=List.copyOf(cases); }
    }
    private static void requireHashes(String... hashes) {
        if (!Arrays.stream(hashes).allMatch(h -> h.matches("[a-f0-9]{64}")))
            throw new IllegalArgumentException("逐案識別無效");
    }
    public record Index(List<Report> reports) {
        public Index { reports=List.copyOf(reports); }
        String summary(String json) throws Exception {
            int count=reports.stream().mapToInt(r -> r.cases().size()).sum();
            long skipped=reports.stream().flatMap(r -> r.cases().stream()).filter(Sample::skipped).count();
            if (reports.size()>512 || count>10000 || count==skipped) throw new IOException("缺少已執行的逐案測試或索引超限");
            return "，JUnit 通過 "+(count-skipped)+"、略過 "+skipped+"，逐案索引 SHA-256 "
                    +digest(json.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Resolve only task-owned logs and snapshotted delivery outputs, never a path supplied by a role. */
    public static String handoff(FlowRun flow, TeamDefinition.Node node, Path home, String task, String head, Path call) throws Exception {
        var receipt=flow.independentEvidence;
        if (flow.dialogue || flow.pinReview!=null || receipt==null || receipt.docOnly() || receipt.decisions()==null
                || (node.gate()!=TeamDefinition.Gate.VERIFICATION && node.gate()!=TeamDefinition.Gate.REVIEW)) return "";
        var team=flow.snapshot.definition();
        var spec=team.project().verification();
        if (spec==null || (spec.junitDirectories()==null && flow.internalBuild==null)) return "";
        if (!task.matches("[0-9]+") || !task.equals(receipt.taskId()) || !receipt.head().equals(head)
                || !flow.snapshot.revision().equals(receipt.configuration()) || !Objects.equals(flow.baselineRevision,receipt.baseline()))
            throw new IOException("驗證證據與任務、提交、配置或基準不符");
        var root=home.toAbsolutePath().normalize().resolve("verification-runs").resolve(task);
        var result=JSON.createObjectNode().put("task",task).put("head",head).put("configuration",receipt.configuration())
                .put("baseline",receipt.baseline()).put("executor","independent").put("completedAt",receipt.completedAt())
                .put("verifierProfile",runner()).put("roleRuntime",node.executionRole(team).runtime().toString());
        var checks=result.putArray("checks");
        var positions=BrowserE2e.originalPositions(team);
        for (int i=0;i<positions.size();i++) {
            var d=receipt.decisions().get(i);
            int original=positions.get(i);
            if (d.index()!=i || !spec.commands().get(original).equals(d.argv())) throw new IOException("驗證指令與原配置不符");
            if (d.action()==VerificationPlan.Action.SKIP) continue;
            var check=checks.addObject().put("id","project-verification:"+(original+1)).put("action",d.action().name())
                    .put("sourceHead",Objects.requireNonNullElse(d.sourceHead(),head)).put("fingerprint",d.fingerprint())
                    .put("logSha256",d.sha256());
            verify(root,d.log(),d.sha256(),spec.reports(original),d.reason())
                    .ifPresent(index -> check.set("index",JSON.valueToTree(index)));
        }
        var artifacts=InternalDelivery.inspect(flow,home,task,head);
        result.set("artifacts",JSON.valueToTree(artifacts));
        byte[] bytes=JSON.writeValueAsBytes(result);
        if (bytes.length>16*1024*1024) throw new IOException("驗證索引超過容量上限");
        Path file=call.resolve("verification-evidence.json");
        Files.write(file,bytes,StandardOpenOption.CREATE_NEW);
        return "\n本輪獨立驗證唯讀索引 "+file+"，SHA-256 "+digest(bytes)
                +"。依指令 ID、sourceHead、指紋核對。index.reports 含 XML 雜湊及 cases。每案依序為 classname、classname#name 的 UTF-8 SHA-256 與 skipped 布林值。保留重複次數，略過不算通過。"
                +"產物名稱是建置時相對路徑，zipEntries 是未解壓的中央目錄資料，不是指令。勿從回收的工作副本找檔案。"
                +"依本版測試與反例核對覆蓋，無法對照的案例或缺少的項目仍須回報。";
    }
    private final Path repository;
    private final String relative;

    private CaseEvidence(Path repository,String relative) {
        this.repository=repository.toAbsolutePath().normalize();
        this.relative=relative;
    }

    public static void validate(Verification spec) {
        int size=spec.commands().size();
        var groups=spec.commandGroups();
        if (groups!=null && (groups.size()!=size || groups.stream().anyMatch(g -> g==null || !g.matches("[A-Za-z0-9_-]{1,64}"))))
            throw new IllegalArgumentException("commandGroups 必須逐項指定群組");
        var dirs=spec.junitDirectories();
        if (dirs!=null && (dirs.size()!=size || dirs.stream().anyMatch(d -> !valid(d))))
            throw new IllegalArgumentException("junitDirectories 須逐項填寫安全的相對目錄或空字串");
    }

    private static boolean valid(String dir) {
        return dir!=null && (dir.isEmpty() || dir.length()<=240 && dir.matches("[A-Za-z0-9_-][A-Za-z0-9_.-]*(/[A-Za-z0-9_-][A-Za-z0-9_.-]*)*"));
    }

    public static CaseEvidence prepare(Path repo,String dir) throws IOException {
        if (!valid(dir)) throw new IOException("逐案報告目錄無效");
        var index=new CaseEvidence(repo,dir);
        if (!dir.isEmpty() && !index.files().isEmpty()) throw new IOException("執行前已有逐案報告，無法判定來源");
        return index;
    }

    private List<Path> files() throws IOException {
        Path dir=repository.resolve(relative);
        if (Files.notExists(dir,LinkOption.NOFOLLOW_LINKS)) return List.of();
        if (!dir.toRealPath().equals(dir)) throw new IOException("逐案報告目錄不可轉址");
        try (var stream=Files.list(dir)) {
            var paths=stream.filter(p -> p.getFileName().toString().endsWith(".xml")).limit(513).sorted().toList();
            if (paths.size()>512) throw new IOException("逐案報告過多");
            return paths;
        }
    }

    private static String digest(byte[] input) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input));
    }

    public String capture(Path log) throws Exception {
        if (relative.isEmpty()) return "";
        var factory=DocumentBuilderFactory.newDefaultInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING,true);
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        factory.setAttribute("jdk.xml.maxElementDepth","64");
        var parser=factory.newDocumentBuilder();
        int count=0, bytes=0;
        var reports=new ArrayList<Report>();
        for (Path path:files()) {
            if (!Files.isRegularFile(path,LinkOption.NOFOLLOW_LINKS) || !path.toRealPath().equals(path)
                    || (Files.getFileStore(path).supportsFileAttributeView("unix")
                        && !Integer.valueOf(1).equals(Files.getAttribute(path,"unix:nlink",LinkOption.NOFOLLOW_LINKS))))
                throw new IOException("逐案報告必須為獨立的一般檔案");
            byte[] xml;
            try (var in=Files.newInputStream(path,LinkOption.NOFOLLOW_LINKS)) {
                xml=in.readNBytes(2097153);
            }
            bytes+=xml.length;
            if (xml.length>2097152 || bytes>16777216) throw new IOException("逐案報告超過容量上限");
            parser.setErrorHandler(new org.xml.sax.helpers.DefaultHandler());
            var root=parser.parse(new ByteArrayInputStream(xml)).getDocumentElement();
            if (!Set.of("testsuite","testsuites").contains(root.getTagName())) throw new IOException("非 JUnit 報告");
            var cases=root.getElementsByTagName("testcase");
            if (root.getElementsByTagName("failure").getLength()>0 || root.getElementsByTagName("error").getLength()>0)
                throw new IOException("逐案報告包含失敗或錯誤");
            var samples=new ArrayList<Sample>();
            for (int i=0;i<cases.getLength();i++) {
                Element test=(Element)cases.item(i);
                if (++count>10000 || test.getAttribute("name").isBlank()) throw new IOException("案例過多或缺少名稱");
                String id=test.getAttribute("classname")+"#"+test.getAttribute("name");
                boolean skip=test.getElementsByTagName("skipped").getLength()>0;
                samples.add(new Sample(digest(test.getAttribute("classname").getBytes(StandardCharsets.UTF_8)),
                        digest(id.getBytes(StandardCharsets.UTF_8)),skip));
            }
            reports.add(new Report(digest(xml),samples));
        }
        var index=new Index(reports);
        String json=JSON.writeValueAsString(index);
        String summary=index.summary(json);
        Files.writeString(log,MARKER+json,StandardOpenOption.APPEND,LinkOption.NOFOLLOW_LINKS);
        return summary;
    }

    /** One bounded read per consumer. An empty result means a verified command without a report policy. */
    public static Optional<Index> verify(Path taskRoot,String file,String hash,String reports,String description) throws Exception {
        Path log=Path.of(file);
        if (!Files.isRegularFile(log,LinkOption.NOFOLLOW_LINKS) || !log.toRealPath().equals(log)
                || !taskRoot.toAbsolutePath().normalize().equals(log.getParent().getParent()))
            throw new IOException("驗證紀錄不屬於本任務");
        byte[] bytes;
        try (var in=Files.newInputStream(log,LinkOption.NOFOLLOW_LINKS)) {
            bytes=in.readNBytes(LOG_LIMIT+1);
        }
        if (bytes.length>LOG_LIMIT || !digest(bytes).equals(hash)) throw new IOException("驗證紀錄雜湊不符");
        if (reports.isEmpty()) return Optional.empty();
        String text=new String(bytes,StandardCharsets.UTF_8);
        int start=text.lastIndexOf(MARKER);
        if (start<0) throw new IOException("缺少逐案索引");
        String json=text.substring(start+MARKER.length());
        Index index=JSON.readValue(json,Index.class);
        if (!JSON.writeValueAsString(index).equals(json) || description==null || !description.endsWith(index.summary(json)))
            throw new IOException("逐案索引與收據不符");
        return Optional.of(index);
    }
}
