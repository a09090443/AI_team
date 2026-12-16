package com.zipe.aiteam.runtime;

import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/** 對外只輸出遮蔽後的診斷；原始 log 仍留在本機供授權查核。 */
public final class Diagnostics {
    private Diagnostics() {}

    public static String safe(String value) {
        return safe(value, System.getenv());
    }

    static String safe(String value, Map<String, String> env) {
        if (value == null) return "（未提供）";
        String result = value;
        for (var entry : env.entrySet()) {
            if (entry.getKey().matches("(?i).*(TOKEN|SECRET|PASSWORD|API_KEY).*")
                    && entry.getValue() != null && entry.getValue().length() >= 6) {
                result = result.replace(entry.getValue(), "[REDACTED]");
            }
        }
        result = result.replaceAll("(?i)(Bearer\\s+)[^\\s\"']+", "$1[REDACTED]");
        result = result.replaceAll("(?:github_pat_|gh[pousr]_|xox[baprs]-|sk-)[A-Za-z0-9_-]+", "[REDACTED]");
        // 同一段英文字母／底線只從開頭掃描一次，避免長回應在每個位置重掃整段。
        // authorization 原先可接在其他字母後面，仍獨立匹配。
        result = result.replaceAll("(?i)((?:(?<![A-Z_])[A-Z_]*(?:TOKEN|PASSWORD|SECRET|API_KEY)|authorization)\\s*[\"']?\\s*[:=]\\s*)(?:\"[^\"]*\"|'[^']*'|[^\\s,;}]+)", "$1[REDACTED]");
        result = result.replaceAll("(?i)(--(?:password|token|api-key|secret)\\s+)(?:\"[^\"]*\"|'[^']*'|[^\\s]+)", "$1[REDACTED]");
        result = result.replaceAll("(https?://)[^/\\s:@]+:[^@\\s/]+@", "$1[REDACTED]@");
        return result;
    }

    public static String clip(String text, int max) {
        String safe = safe(text);
        return safe.length() <= max ? safe : safe.substring(0, max) + "…（完整證據見本機紀錄）";
    }

    /** 底層先顯示，避免外層訊息與截斷掩蓋真正的系統錯誤。 */
    /**
     * 回給使用者看的版本：不出現例外類別名與呼叫脈絡，那些寫進稽核紀錄給管理者。
     *
     * 本專案以 IllegalArgumentException 表示「這個操作現在不能做」，訊息本來就是寫給人看的句子，原樣回覆；
     * 其他例外是系統本身出錯，明講不是使用者的操作造成的。
     * #1017 使用者收到「沒有建立承接任務：IllegalArgumentException: …」而看不懂，就是少了這一層。
     */
    public static String forUser(Throwable error) {
        if (error instanceof IllegalArgumentException && error.getMessage() != null && !error.getMessage().isBlank())
            return error.getMessage();
        String message = error == null ? null : error.getMessage();
        return "系統處理時發生錯誤，不是你的操作造成的"
                + (message == null || message.isBlank() ? "。" : "：" + clip(message, 300))
                + "\n這要修系統才能解決：請把任務編號與這段訊息交給維護這套系統的人（例如 Claude Code）。";
    }

    public static String describe(Throwable error) {
        var causes = new ArrayList<String>();
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable e = error; e != null && seen.add(e) && causes.size() < 8; e = e.getCause()) {
            causes.add(e.getClass().getSimpleName() + ": " + clip(e.getMessage(), 1600));
        }
        Collections.reverse(causes);
        return String.join("\n呼叫脈絡：", causes);
    }

    public static String toolFailures(com.fasterxml.jackson.databind.JsonNode failures) {
        if (failures == null || !failures.isArray() || failures.isEmpty()) return "";
        StringBuilder detail = new StringBuilder();
        int shown = 0;
        for (var f : failures) {
            if (shown++ == 5) {
                detail.append("\n其餘 ").append(failures.size() - 5).append(" 筆見完整事件紀錄。");
                break;
            }
            var input = f.path("tool_input");
            detail.append("\n工具：").append(clip(f.path("tool_name").asText("未提供"), 80))
                  .append("；呼叫 ID：").append(clip(f.path("tool_use_id").asText("未提供"), 100))
                  .append("\n操作：").append(clip(input.path("command").asText(
                          input.path("file_path").asText("runtime 未提供操作內容")), 350))
                  .append("\n觀察錯誤：").append(clip(f.path("reason").asText(
                          "runtime 回報工具遭拒，未提供具體拒絕理由；不可據此判定是哪層權限"), 450));
        }
        return detail.toString();
    }
}
