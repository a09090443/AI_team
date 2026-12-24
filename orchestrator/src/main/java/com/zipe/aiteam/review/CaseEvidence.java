package com.zipe.aiteam.review;

import com.zipe.aiteam.flow.TeamDefinition.Verification;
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
        int count=0, skipped=0, bytes=0;
        var body=new StringBuilder();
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
            body.append("xml ").append(digest(xml)).append('\n');
            for (int i=0;i<cases.getLength();i++) {
                Element test=(Element)cases.item(i);
                if (++count>10000 || test.getAttribute("name").isBlank()) throw new IOException("案例過多或缺少名稱");
                String id=test.getAttribute("classname")+"#"+test.getAttribute("name");
                boolean skip=test.getElementsByTagName("skipped").getLength()>0;
                if (skip) skipped++;
                body.append(skip?"skip ":"pass ").append(digest(id.getBytes(StandardCharsets.UTF_8))).append('\n');
            }
        }
        if (count==0 || count==skipped) throw new IOException("缺少已執行的逐案測試");
        String summary="，JUnit 通過 "+(count-skipped)+"、略過 "+skipped+"，逐案索引 SHA-256 "
                +digest(body.toString().getBytes(StandardCharsets.UTF_8));
        Files.writeString(log,"\n"+body+summary+"\n",StandardOpenOption.APPEND,LinkOption.NOFOLLOW_LINKS);
        return summary;
    }
}
