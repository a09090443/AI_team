package com.zipe.aiteam.store;

import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;
import java.util.zip.GZIPOutputStream;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只封存協調器產生的標準派工檔，不遍歷代理工作區。 */
public final class DispatchArchive {
    private static final int LIMIT=16*1024*1024;
    private static final Pattern SECRET=Pattern.compile("-----BEGIN .*PRIVATE KEY|xox[baprs]-|xapp-|gh[pousr]_|sk-[\\w-]{20,}");
    private static final List<String> NAMES=List.of("system.md","input.json","prompt.md","schema.json","rejected.json");

    private DispatchArchive() {}

    public static void save(JdbcTemplate db, String scope, Path home, String task, Path system) throws Exception {
        if (scope==null || scope.isBlank() || system==null) return;
        if (!scope.matches("[A-Za-z0-9_.-]{1,100}") || !task.matches("[0-9]+"))
            throw new IOException("無效的封存範圍");
        Path root=home.toAbsolutePath().normalize().resolve("flow-assets");
        Path dir=system.toAbsolutePath().normalize().getParent();
        if (!dir.startsWith(root.resolve(task)) || dir.getNameCount()!=root.getNameCount()+3) return;
        String call=dir.getFileName().toString();
        if (!call.matches("[A-Za-z0-9_#.-]+-call-[A-Za-z0-9_]+")) return;
        if (!dir.toRealPath().equals(dir)) throw new IOException("派工目錄包含連結");
        var names=new ArrayList<>(NAMES);
        names.add(call.substring(0,call.lastIndexOf("-call-"))+"-handoff-reports.json");
        String saved=Files.getLastModifiedTime(dir).toInstant().toString();
        for (String name:names) {
            Path file=dir.resolve(name);
            if (!Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)) continue;
            if (Files.getFileStore(file).supportsFileAttributeView("unix")
                    && ((Number)Files.getAttribute(file,"unix:nlink",LinkOption.NOFOLLOW_LINKS)).intValue()!=1)
                throw new IOException("拒絕封存硬連結");
            byte[] raw;
            try (var in=Files.newInputStream(file,LinkOption.NOFOLLOW_LINKS)) {
                raw=in.readNBytes(LIMIT+1);
            }
            if (raw.length>LIMIT || SECRET.matcher(new String(raw,java.nio.charset.StandardCharsets.UTF_8)).find())
                throw new IOException("派工內容超出上限或可能含有機密");
            var digest=HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
            var buf=new ByteArrayOutputStream();
            try (var gzip=new GZIPOutputStream(buf)) { gzip.write(raw); }
            boolean smaller=buf.size()<raw.length;
            db.update("INSERT INTO artifact_blob(scope,digest,codec,raw_size,content) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING",
                    scope,digest,smaller?"gzip":"none",raw.length,smaller?buf.toByteArray():raw);
            db.update("INSERT INTO task_artifact(scope,task_id,path,digest,saved) VALUES(?,?,?,?,?) ON CONFLICT DO NOTHING",
                    scope,task,root.relativize(file).toString().replace('\\','/'),digest,saved);
        }
    }
}
