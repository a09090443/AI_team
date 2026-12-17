package com.zipe.aiteam.support;

import com.fasterxml.jackson.databind.*;
import java.io.*;
import java.util.concurrent.*;
import static java.nio.charset.StandardCharsets.UTF_8;

/** No shell, workspace, module search, agent environment or network. Fail closed without user systemd. */
final class FilterSandbox {
    private FilterSandbox() {}
    static final ObjectMapper JSON=new ObjectMapper().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    static void check(String source,String input,String expected) throws IOException,InterruptedException {
        if (!run(source,input).equals(JSON.readTree(expected))) throw new IOException("輸出不符");
    }
    static JsonNode run(String source,String input) throws IOException,InterruptedException {
        if (source.matches("(?s).*\\b(?:import|include|module)\\b.*") || source.isBlank() || source.length()>12000 || input.isBlank() || input.length()>12000)
            throw new IOException("輸入長度無效");
        String data=JSON.readTree(input).toString();
        ProcessBuilder b=new ProcessBuilder("/usr/bin/systemd-run","--user","--pipe","--wait","--collect","-q",
                "-p","PrivateNetwork=true","-p","PrivateDevices=yes","-p","ProtectHome=true","-p","PrivateTmp=true",
                "-p","NoNewPrivileges=true","-p","ProtectSystem=strict","-p","SystemCallFilter=~@network-io @mount @debug @privileged @resources @reboot @swap @raw-io @module @obsolete @clock @ipc",
                "-p","InaccessiblePaths=/run","-p","RestrictNamespaces=yes","-p","MemoryMax=128M","-p","TasksMax=8",
                "-p","RuntimeMaxSec=5","-p","LimitFSIZE=0","-p","CPUQuota=100%",
                "/usr/bin/env","-i","/usr/bin/jq","-L","/nonexistent","-c","--",source);
        b.redirectError(ProcessBuilder.Redirect.DISCARD);
        Process process=b.start();
        try {
            try(var in=process.getOutputStream()){in.write(data.getBytes(UTF_8));}
            byte[] bytes=process.getInputStream().readNBytes(16385);
            if(bytes.length==0 || bytes.length>16384 || !process.waitFor(8,TimeUnit.SECONDS) || process.exitValue()!=0)
                throw new IOException("隔離執行失敗或輸出超限");
            return JSON.readTree(bytes);
        } finally {process.destroyForcibly();}
    }
}
