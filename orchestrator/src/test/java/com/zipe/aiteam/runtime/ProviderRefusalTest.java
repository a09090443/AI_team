package com.zipe.aiteam.runtime;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class ProviderRefusalTest {
    /** #1072（2026-12-06）implementation.stdout.json 的判定欄位。 */
    static final String REFUSED = "{\"type\":\"result\",\"subtype\":\"success\",\"is_error\":true,\"stop_reason\":\"refusal\","
            + "\"terminal_reason\":\"api_error\",\"result\":\"API Error: Opus 5.5's safeguards flagged this message. "
            + "Try rephrasing the request in a new session or change your model.\"}";

    @Test void claude拒答辨識為供應商拒答() {
        assertThatThrownBy(() -> ProviderRefusal.check("claude-code", REFUSED, "log"))
                .isInstanceOfSatisfying(ProviderRefusal.class, e -> {
                    assertThat(e.runtime()).isEqualTo("claude-code");
                    assertThat(e.getMessage()).contains("safeguards").contains("證據：log");
                });
    }

    @Test void 一般結果與文字提到refusal不算拒答() {
        assertThatCode(() -> ProviderRefusal.check("claude-code",
                "{\"is_error\":false,\"stop_reason\":\"end_turn\",\"result\":\"stop_reason refusal 是什麼\"}", "log")).doesNotThrowAnyException();
        assertThatCode(() -> ProviderRefusal.check("claude-code", "not json", "log")).doesNotThrowAnyException();
        assertThatCode(() -> ProviderRefusal.check("codex", REFUSED, "log")).doesNotThrowAnyException();
    }

    @Test void 包在其他例外裡也找得到() {
        var refusal = new ProviderRefusal("claude-code", "x");
        assertThat(ProviderRefusal.find(new RuntimeException("wrap", refusal))).isSameAs(refusal);
        assertThat(ProviderRefusal.find(new RuntimeException("x"))).isNull();
    }
}
