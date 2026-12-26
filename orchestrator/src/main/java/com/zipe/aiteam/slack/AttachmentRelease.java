package com.zipe.aiteam.slack;

import com.slack.api.methods.MethodsClient;
import com.zipe.aiteam.flow.Attachments.Candidate;
import java.io.*;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** The operator's independent approval directory is outside all agent workspaces.
 * Copy once, verify the exact bytes that will be sent, and never reopen the producer's path. */
final class AttachmentRelease {
    private AttachmentRelease() {}
    private static final long LIMIT=64L*1024*1024;

    static String send(Path home,MethodsClient client,String channel,String thread,List<Candidate> files) {
        if (home==null || client==null || channel==null || channel.isBlank() || thread==null || thread.isBlank()
                || files==null || files.isEmpty() || files.size()>10) return SlackNotifier.RETAINED;
        Path staging=null;
        var copies=new ArrayList<Candidate>();
        try {
            var approvals=home.resolve("attachment-approvals");
            if (!Files.isDirectory(approvals,NOFOLLOW_LINKS) || !approvals.equals(approvals.toRealPath())) return SlackNotifier.RETAINED;
            staging=Files.createTempDirectory(approvals,"send-");
            long budget=LIMIT;
            for(var f:files) {
                if (!Files.isRegularFile(f.file(),NOFOLLOW_LINKS) || !f.file().toAbsolutePath().equals(f.file().toRealPath())
                        || Files.size(f.file())>budget || f.name()==null || f.title()==null) return SlackNotifier.RETAINED;
                var copy=Files.createTempFile(staging,"content-",".bin");
                copies.add(new Candidate(copy,f.name(),f.title()));
                var md=MessageDigest.getInstance("SHA-256");
                try(var in=Files.newInputStream(f.file(),NOFOLLOW_LINKS);var out=Files.newOutputStream(copy)) {
                    byte[] buf=new byte[65536];
                    for(int n;(n=in.read(buf))>=0;) {
                        if ((budget-=n)<0) return SlackNotifier.RETAINED;
                        md.update(buf,0,n);
                        out.write(buf,0,n);
                    }
                }
                if (Files.size(copy)==0) return SlackNotifier.RETAINED;
                String digest=HexFormat.of().formatHex(md.digest());
                var permit=SlackAnswers.read(approvals.resolve(digest+".json"));
                if (!permit.path("approved").isBoolean() || !permit.path("approved").booleanValue()
                        || !digest.equals(permit.path("sha256").textValue())
                        || !channel.equals(permit.path("channel").textValue()) || !thread.equals(permit.path("thread").textValue())
                        || !f.name().equals(permit.path("name").textValue()) || !f.title().equals(permit.path("title").textValue())
                        || !permit.path("reviewer").isTextual() || permit.path("reviewer").asText().isBlank()
                        || !java.time.Instant.parse(permit.path("expires").asText()).isAfter(java.time.Instant.now()))
                    return SlackNotifier.RETAINED;
            }
            return SlackNotifier.upload(client,channel,thread,List.copyOf(copies));
        } catch(Exception unavailable) {
            return SlackNotifier.RETAINED;
        } finally {
            for(var c:copies) remove(c.file());
            if (staging!=null) remove(staging);
        }
    }

    private static void remove(Path path) {
        try { Files.deleteIfExists(path); }
        catch(IOException e) { org.slf4j.LoggerFactory.getLogger(AttachmentRelease.class).warn("附件暫存清理失敗，請查核外送目錄"); }
    }
}
