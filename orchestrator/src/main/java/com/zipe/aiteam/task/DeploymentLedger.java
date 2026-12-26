package com.zipe.aiteam.task;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.file.*;
import java.util.Set;

/** 依固定執行器的作業紀錄，判斷某次部署之後，同一目標是否又被別的任務動過。 */
public final class DeploymentLedger {
    private static final ObjectMapper JSON = new ObjectMapper();
    /** 只準備檔案或只讀狀態，不會換掉執行中的服務。與 client.py 的 deployment_replaced 一致。 */
    private static final Set<String> HARMLESS = Set.of("prepare", "health", "diagnose");

    private DeploymentLedger() {}

    /** 已被取代時回傳要交給部署節點的原因；沒有被取代回 null。已綁定部署代號的驗收作業不算。 */
    public static String replacedReason(Path home, String target, long since, String ownTask) {
        String other = replacedBy(home, target, since, ownTask);
        return other == null ? null : "沙箱上的服務在本任務部署後已被任務 #" + other + " 的作業更動，不能沿用原部署；請重新執行 start 後再驗收";
    }

    static String replacedBy(Path home, String target, long since, String ownTask) {
        Path base = home.resolve("operation-jobs");
        if (Files.isSymbolicLink(base) || !Files.isDirectory(base, LinkOption.NOFOLLOW_LINKS)) return null;
        try (var files = Files.walk(base, 2)) {
            for (Path file : files.filter(p -> p.getFileName().toString().matches("[0-9a-f]{32}\\.json")).toList()) {
                String task = file.getParent().getFileName().toString();
                if (task.equals(ownTask) || !task.matches("[0-9]+")
                        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || Files.size(file) > 65536) continue;
                JsonNode job = JSON.readTree(file.toFile());
                if (target.equals(job.path("target").asText()) && job.path("updated").asLong() > since
                        && !HARMLESS.contains(job.path("action").asText())
                        && job.path("deployment_generation").asText().isBlank()) return task;
            }
        } catch (java.io.IOException e) { throw new IllegalStateException("作業紀錄無法讀取；保留現場，不猜測部署是否仍有效", e); }
        return null;
    }
}
