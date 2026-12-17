package com.zipe.aiteam.support;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zipe.aiteam.runtime.Diagnostics;
import java.io.*;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;
import static com.zipe.aiteam.support.Workshop.hash;

/** Only a preinstalled interpreter is executable. Tool source is stdin data, never argv or a path. */
final class SourceSandbox {
    private SourceSandbox() {}
    static final ObjectMapper JSON = new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    static String digest(Path root) throws Exception {
        var sha = MessageDigest.getInstance("SHA-256");
        try (var stream=Files.walk(root)) {
            for (Path p:stream.sorted().toList()) {
                if (Files.isDirectory(p,LinkOption.NOFOLLOW_LINKS)) continue;
                if (!Files.isRegularFile(p,LinkOption.NOFOLLOW_LINKS)) throw new IOException("執行環境含連結或特殊檔");
                sha.update(root.relativize(p).toString().getBytes(UTF_8));
                sha.update((byte)0);
                try (var in = new DigestInputStream(Files.newInputStream(p,LinkOption.NOFOLLOW_LINKS),MessageDigest.getInstance("SHA-256"))) {
                    in.transferTo(OutputStream.nullOutputStream());
                    sha.update(in.getMessageDigest().digest());
                }
            }
        }
        return HexFormat.of().formatHex(sha.digest());
    }

    static ObjectNode run(Path home, String pin, String version, String source, String input, Path out, String expected) throws Exception {
        if (pin==null || !pin.matches("[0-9a-f]{64}")) throw new IOException("未授權執行器");
        Path root=home.resolve("support-runners").resolve(pin).toAbsolutePath().normalize();
        if (!root.toString().matches("/[A-Za-z0-9_./-]+") || !root.equals(root.toRealPath()) || !pin.equals(digest(root)))
            throw new IOException("執行器版本或路徑不符");
        var payload=JSON.createObjectNode().put("source",source);
        payload.set("input",JSON.readTree(input));
        Files.createDirectory(out);
        var receipt=JSON.createObjectNode().put("runner",pin).put("version",version).put("sourceSha256",hash(source))
                .put("inputHash",hash(input)).put("scope","private-network/read-only-profile/output-only")
                .put("started",java.time.Instant.now().toString()).put("passed",false);
        long start=System.nanoTime();
        try {
            var builder=new ProcessBuilder("/usr/bin/systemd-run","--user","--pipe","--wait","--collect","-q",
                    "-p","PrivateNetwork=yes","-p","PrivateDevices=yes","-p","ProtectHome=tmpfs",
                    "-p","ProtectSystem=strict","-p","PrivateTmp=yes","-p","BindReadOnlyPaths="+root+":/mnt",
                    "-p","NoNewPrivileges=yes","-p","InaccessiblePaths=/run","-p","MemoryMax=1G",
                    "-p","TasksMax=160","-p","RuntimeMaxSec=45","-p","CPUQuota=200%","-p","LimitFSIZE=16777216",
                    "-p","TemporaryFileSystem=/tmp:size=128M","-p","ProtectProc=invisible",
                    "/usr/bin/env","-i","HOME=/tmp","PATH=/usr/bin:/bin","/mnt/node","/mnt/run.cjs");
            builder.redirectError(ProcessBuilder.Redirect.DISCARD);
            Process process=builder.start();
            try {
                try (var sink=process.getOutputStream()) { JSON.writeValue(sink,payload); }
                var bytes=process.getInputStream().readNBytes(4194305);
                if (bytes.length>4194304 || !process.waitFor(5,TimeUnit.SECONDS)) throw new IOException("逾時或輸出超限");
                receipt.put("exit",process.exitValue());
                if (process.exitValue()!=0) throw new IOException("環境或操作失敗");
                var response=JSON.readTree(bytes);
                if (response==null) throw new IOException("無執行結果");
                var reason=response.path("error").asText();
                if (reason.matches("[A-Za-z0-9_.-]{1,80}")) throw new IOException("隔離執行器拒絕："+reason);
                var result=response.required("result");
                if (result.toString().length()>2000 || !Diagnostics.safe(result.toString()).equals(result.toString())
                        || expected!=null && !result.equals(JSON.readTree(expected))) throw new IOException("結果與預期不符或輸出不安全");
                var files=response.required("files");
                if (!files.isObject() || files.size()>8) throw new IOException("產物規格不符");
                var hashes=receipt.putObject("files");
                for (var it=files.fields();it.hasNext();) {
                    var item=it.next();
                    String name=item.getKey();
                    if (!name.matches("[a-zA-Z0-9_-]{1,64}\\.[a-zA-Z0-9]{1,8}")) throw new IOException("禁止的產物路徑");
                    byte[] data=Base64.getDecoder().decode(item.getValue().asText());
                    if (data.length==0) throw new IOException("空產物");
                    Files.write(out.resolve(name),data,StandardOpenOption.CREATE_NEW);
                    hashes.put(name,HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data)));
                }
                receipt.set("result",result);
                receipt.put("outputHash",hash(response.toString())).put("passed",true);
                return receipt;
            } finally { process.destroyForcibly(); }
        } finally {
            receipt.put("elapsedMillis",TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start));
            Files.writeString(out.resolve("execution.json"),receipt.toString(),StandardOpenOption.CREATE_NEW);
        }
    }
}
