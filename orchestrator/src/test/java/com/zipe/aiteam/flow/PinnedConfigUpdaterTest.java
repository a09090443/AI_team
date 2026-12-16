package com.zipe.aiteam.flow;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.assertj.core.api.Assertions.*;

/** 核准新版釘選腳本後寫回 overlay 與線上 teams：只改一個值、先備份，條件不符就整個不寫。 */
class PinnedConfigUpdaterTest {
    static final String OLD = "a".repeat(64), NEW = "b".repeat(64);
    static final String CONFIG = """
            {
              "project": {
                "operations": {
                  "sandbox-e2e": {
                    "nodes": ["qa"], "directory": ".",
                    "argv": ["python3", "/x/skills/service-build/scripts/client.py", "exec", "qa/sandbox-e2e.sh"],
                    "writes": ["ai-team-sandbox"],
                    "scriptSha256": "%s"
                  }
                }
              }
            }
            """;
    @TempDir Path tmp;
    Path overlay, teams, home;
    final ScriptPinChange.Pending pending = new ScriptPinChange.Pending("sandbox-e2e", "qa/sandbox-e2e.sh", OLD, NEW, "h");

    @BeforeEach void files() throws Exception {
        overlay = Files.createDirectories(tmp.resolve("team-overlay"));
        teams = Files.createDirectories(tmp.resolve("teams"));
        home = tmp.resolve("home");
        Files.writeString(overlay.resolve("p.json"), CONFIG.formatted(OLD));
        Files.writeString(teams.resolve("p.json"), CONFIG.formatted(OLD));
    }

    @Test void updatesBothCopiesWithOnlyThePinChangedAndKeepsABackup() throws Exception {
        var result = PinnedConfigUpdater.update(teams.resolve("p.json"), overlay, home, pending);
        assertThat(result.written()).isTrue();
        assertThat(Files.readString(overlay.resolve("p.json"))).isEqualTo(CONFIG.formatted(NEW));
        assertThat(Files.readString(teams.resolve("p.json"))).isEqualTo(CONFIG.formatted(NEW));
        assertThat(Files.readString(result.backup().resolve("overlay/p.json"))).isEqualTo(CONFIG.formatted(OLD));
        assertThat(Files.readString(result.backup().resolve("teams/p.json"))).isEqualTo(CONFIG.formatted(OLD));
        try (var listing = Files.list(overlay)) { assertThat(listing.toList()).containsExactly(overlay.resolve("p.json")); }

        PinnedConfigUpdater.rollback(result);
        assertThat(Files.readString(overlay.resolve("p.json"))).isEqualTo(CONFIG.formatted(OLD));
        assertThat(Files.readString(teams.resolve("p.json"))).isEqualTo(CONFIG.formatted(OLD));
    }

    @Test void aSecondMissingOperationPreventsPartialPromotion() throws Exception {
        var other = new ScriptPinChange.Pending("qa", "qa/other.sh", OLD, NEW, "h");
        var result = PinnedConfigUpdater.update(teams.resolve("p.json"), overlay, home, java.util.List.of(pending, other));
        assertThat(result.written()).isFalse();
        assertThat(Files.readString(teams.resolve("p.json"))).isEqualTo(CONFIG.formatted(OLD));
        assertThat(Files.readString(overlay.resolve("p.json"))).isEqualTo(CONFIG.formatted(OLD));
    }

    @Test void writesNothingWhenAnyConditionDoesNotHold() throws Exception {
        assertThat(PinnedConfigUpdater.update(teams.resolve("p.json"), tmp.resolve("missing"), home, pending).written()).isFalse();
        assertThat(PinnedConfigUpdater.update(null, overlay, home, pending).written()).isFalse();
        // 線上 teams 已被改成別的值：兩份都不寫。
        Files.writeString(teams.resolve("p.json"), CONFIG.formatted("c".repeat(64)));
        var stale = PinnedConfigUpdater.update(teams.resolve("p.json"), overlay, home, pending);
        assertThat(stale.written()).isFalse();
        assertThat(stale.message()).contains(NEW);
        assertThat(Files.readString(overlay.resolve("p.json"))).isEqualTo(CONFIG.formatted(OLD));
        // 腳本路徑不同。
        Files.writeString(teams.resolve("p.json"), CONFIG.formatted(OLD).replace("qa/sandbox-e2e.sh", "qa/other.sh"));
        assertThat(PinnedConfigUpdater.update(teams.resolve("p.json"), overlay, home, pending).written()).isFalse();
        // 舊值出現兩次，無法安全替換。
        Files.writeString(teams.resolve("p.json"), CONFIG.formatted(OLD).replace("\"writes\"", "\"note\": \"" + OLD + "\", \"writes\""));
        assertThat(PinnedConfigUpdater.update(teams.resolve("p.json"), overlay, home, pending).written()).isFalse();
        assertThat(Files.readString(overlay.resolve("p.json"))).isEqualTo(CONFIG.formatted(OLD));
        assertThat(Files.exists(home)).isFalse();
    }
}
