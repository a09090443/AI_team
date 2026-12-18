package com.zipe.aiteam.slack;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/** 同一台 VM 多個實例時，系統訊息必須顯示各自主 App 的名稱，不能被寫死的名字覆蓋。 */
class SystemIdentityTest {
    @Test void restrictedDetailsDoNotReachPreviewBlocksOrSummary() throws Exception {
        for (String detail : java.util.List.of("五問 Q3=PASS", "工作區=/home/user", "發現資安漏洞", "Authorization: Bearer foo",
                "10.0.0.3", "https://example.invalid", "CVE-2026-0000", "ssh admin", "密碼", "SESSION_ID", "xoxb-1234")) {
            assertThat(SlackAudience.outbound("任務 #42 " + detail)).isEqualTo("任務 #42｜" + SlackAudience.PRIVATE);
            assertThat(SlackAudience.visible(SlackBlocks.progressBlocks("42", detail))).isFalse();
            assertThat(SlackAudience.visible(HumanGate.single("42", "請確認", "執行", detail))).isFalse();
            assertThat(SlackAudience.prose(detail)).isEmpty();
        }
        assertThat(SlackAudience.visible(HumanGate.single("42", "請先檢閱", "核准新版驗收腳本",
                "核准驗收腳本 sandbox-e2e " + "a".repeat(64) + " " + "b".repeat(40)))).isTrue();
        var report = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
                .put("summary", "分頁後查詢條件遺失").put("route", "internal").put("hidden", "秘密資料");
        assertThat(SlackAudience.summary(report)).isEqualTo("分頁後查詢條件遺失");
        assertThat(SlackAudience.visible(SlackBlocks.progressBlocks("42", "驗收中"))).isTrue();
        assertThat(SlackAudience.visible(PlanReview.buttons(new PlanReview.Decision("42", "plan", "a".repeat(64),
                "b".repeat(64), "c".repeat(64))))).isTrue();
    }

    @Test void systemMessagesKeepTheMainAppsOwnName() {
        assertThat(SlackNotifier.overridesName(SlackNotifier.Identity.SYSTEM, false)).isFalse();
    }

    @Test void sharedMessagesKeepMainAppIdentity() {
        assertThat(SlackNotifier.overridesName(SlackNotifier.Identity.PM, false)).isFalse();
        assertThat(SlackNotifier.overridesName(SlackNotifier.Identity.PM, true)).isFalse();
    }

    @Test void fallbackNameIsNotAnotherProjectsApp() {
        assertThat(SlackNotifier.Identity.SYSTEM.username).doesNotContain("zipe");
    }
}
