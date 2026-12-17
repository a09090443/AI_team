package com.zipe.aiteam.monitor;

import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPInputStream;
import java.security.MessageDigest;
import org.springframework.jdbc.core.JdbcTemplate;

final class ArchivedInputs {
    private final JdbcTemplate db;
    private final String scope;

    ArchivedInputs(JdbcTemplate db, String scope) {
        this.db = db;
        this.scope = scope;
    }

    List<PromptFiles.Call> calls(Path home, String task) throws IOException {
        var live = PromptFiles.calls(home, task);
        if (scope == null || scope.isBlank()) return live;
        Map<String,PromptFiles.Call> all = new LinkedHashMap<>();
        for (var c : live) all.put(c.revision()+"/"+c.call(),c);
        db.query("""
            SELECT path,saved FROM task_artifact WHERE scope=? AND task_id=?
            ORDER BY saved DESC,path LIMIT 4000
            """, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
            var p = rs.getString(1).split("/");
            if (p.length!=4 || !task.equals(p[0]) || !PromptFiles.allowed(p[1],p[2],p[3])) return;
            String key = p[1]+"/"+p[2];
            var old = all.get(key);
            var files = new TreeSet<String>();
            if (old!=null) files.addAll(old.files());
            files.add(p[3]);
            all.put(key,new PromptFiles.Call(p[1],p[2],p[2].substring(0,p[2].lastIndexOf("-call-")),
                    old==null?rs.getString(2):old.modifiedAt(),List.copyOf(files)));
        },scope,task);
        return all.values().stream().sorted(Comparator.comparing(PromptFiles.Call::modifiedAt).reversed())
                .limit(PromptFiles.MAX_CALLS).toList();
    }

    PromptFiles.Content read(Path home, String task, String rev, String call, String file, List<String> secrets)
            throws IOException {
        try {
            return PromptFiles.read(home,task,rev,call,file,secrets);
        } catch (NoSuchFileException missing) {
            if (scope==null || scope.isBlank() || !PromptFiles.allowed(rev,call,file)) throw missing;
            var rows = db.queryForList("""
                SELECT digest,codec,raw_size,CASE WHEN length(content)<=16777216 THEN content END payload
                FROM task_artifact JOIN artifact_blob USING(scope,digest)
                WHERE scope=? AND task_id=? AND path=? ORDER BY saved DESC LIMIT 1
                """,scope,task,String.join("/",task,rev,call,file));
            if (rows.isEmpty()) throw missing;
            var row=rows.get(0);
            long size=((Number)row.get("raw_size")).longValue();
            if (size<0 || size>16777216 || !(row.get("payload") instanceof byte[] data))
                throw new IOException("封存大小不符");
            var source=new ByteArrayInputStream(data);
            try (InputStream in=switch(row.get("codec").toString()) {
                case "gzip" -> new GZIPInputStream(source);
                case "none" -> source;
                default -> throw new IOException("未知編碼");
            }) {
                byte[] raw=in.readNBytes((int)size+1);
                var sha=MessageDigest.getInstance("SHA-256").digest(raw);
                if (raw.length!=size || !HexFormat.of().formatHex(sha).equals(row.get("digest")))
                    throw new IOException("封存內容不符");
                String text=new String(raw,0,Math.min(raw.length,PromptFiles.MAX_BYTES),java.nio.charset.StandardCharsets.UTF_8);
                return new PromptFiles.Content(rev,call,file,Redaction.apply(text,secrets),size,size>PromptFiles.MAX_BYTES);
            } catch (java.security.NoSuchAlgorithmException ex) {
                throw new IOException(ex);
            }
        }
    }
}
