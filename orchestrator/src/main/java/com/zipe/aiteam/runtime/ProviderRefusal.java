package com.zipe.aiteam.runtime;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

/**
 * 模型供應商的安全機制拒絕回答這一輪（Claude 的 stop_reason=refusal）。
 *
 * 與帳號問題不同：帳號正常、別的對話或別的模型通常能做，所以流程會先開新對話重試，
 * 再被拒就換同節點另一個 runtime 的合格角色，兩條路都失敗才停給人（#1072，2026-12-06）。
 *
 * 只看結果 JSON 的 stop_reason 欄位，不掃描工具輸出或 agent 文字。判定來源：
 * Claude Code 2.1.x 實際輸出 {"is_error":true,"stop_reason":"refusal","terminal_reason":"api_error", ...}，
 * result 為「API Error: …safeguards flagged this message…Try rephrasing the request in a new session or change your model.」
 */
public final class ProviderRefusal extends AgentRuntime.RuntimeExecutionException {
    private final String runtime;

    public ProviderRefusal(String runtime, String message) {
        super(message);
        this.runtime = runtime;
    }
    public String runtime() { return runtime; }

    static void check(String runtime, String output, String evidence) throws ProviderRefusal {
        if (!"claude-code".equals(runtime) || output == null || output.isBlank()) return;
        try {
            JsonNode r = new ObjectMapper().readTree(output);
            if (r == null || !"refusal".equals(r.path("stop_reason").asText(""))) return;
            throw new ProviderRefusal(runtime, "模型供應商的安全機制拒絕回答這一輪（stop_reason=refusal）："
                    + Diagnostics.clip(r.path("result").asText(""), 1200) + "\n證據：" + evidence);
        } catch (java.io.IOException ignored) { /* 無法解析就不推論成拒答 */ }
    }

    public static ProviderRefusal find(Throwable error) {
        for (int i = 0; error != null && i < 10; i++, error = error.getCause())
            if (error instanceof ProviderRefusal r) return r;
        return null;
    }
}
