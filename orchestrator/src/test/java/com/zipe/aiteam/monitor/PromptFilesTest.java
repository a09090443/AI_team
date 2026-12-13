package com.zipe.aiteam.monitor;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.*;

class PromptFilesTest {
    @TempDir Path home;

    private Path call(String revision, String name) throws Exception {
        Path dir = Files.createDirectories(home.resolve("flow-assets/1001").resolve(revision).resolve(name));
        Files.writeString(dir.resolve("system.md"), "你是建置者");
        Files.writeString(dir.resolve("prompt.md"), "token xoxb-1234567890-abcdefghij 與 ghp_abcdefghijklmnopqrstuvwxyz123456");
        Files.writeString(dir.resolve("input.json"), "{\"secret\":\"my-github-token-value\"}");
        Files.writeString(dir.resolve("notes.txt"), "不在白名單");
        return dir;
    }

    @Test void listsOnlyCallDirectoriesAndAllowedFiles() throws Exception {
        call("rev1", "implementation-call-123");
        Files.createDirectories(home.resolve("flow-assets/1001/rev1/not-a-call"));
        Files.writeString(home.resolve("flow-assets/1001/rev1/implementation.md"), "節點系統提示");

        var calls = PromptFiles.calls(home, "1001");
        assertThat(calls).singleElement().satisfies(c -> {
            assertThat(c.node()).isEqualTo("implementation");
            assertThat(c.revision()).isEqualTo("rev1");
            assertThat(c.files()).containsExactly("input.json", "prompt.md", "system.md");
        });
        assertThat(PromptFiles.calls(home, "1002")).isEmpty();
    }

    @Test void readRedactsTokensAndKnownSecrets() throws Exception {
        call("rev1", "implementation-call-123");
        var content = PromptFiles.read(home, "1001", "rev1", "implementation-call-123", "prompt.md", List.of());
        assertThat(content.text()).doesNotContain("xoxb-1234567890").doesNotContain("ghp_abcdef").contains(Redaction.MASK);
        var input = PromptFiles.read(home, "1001", "rev1", "implementation-call-123", "input.json", List.of("my-github-token-value"));
        assertThat(input.text()).doesNotContain("my-github-token-value");
        assertThat(content.truncated()).isFalse();
    }

    @Test void rejectsTraversalAndUnlistedFiles() throws Exception {
        call("rev1", "implementation-call-123");
        Files.writeString(home.resolve("flow-assets/1001/secret.md"), "x");
        assertThatThrownBy(() -> PromptFiles.read(home, "1001", "..", "implementation-call-123", "system.md", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PromptFiles.read(home, "1001", "rev1", "implementation-call-123", "../../secret.md", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PromptFiles.read(home, "1001", "rev1", "implementation-call-123", "notes.txt", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> PromptFiles.read(home, "1001", "rev1", "other-call-9", "system.md", List.of()))
                .isInstanceOf(NoSuchFileException.class);
        assertThatThrownBy(() -> PromptFiles.read(home, "../1", "rev1", "implementation-call-123", "system.md", List.of()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void truncatesLargeFiles() throws Exception {
        Path dir = call("rev1", "implementation-call-123");
        Files.writeString(dir.resolve("prompt.md"), "a".repeat(PromptFiles.MAX_BYTES + 10));
        var content = PromptFiles.read(home, "1001", "rev1", "implementation-call-123", "prompt.md", List.of());
        assertThat(content.truncated()).isTrue();
        assertThat(content.text()).hasSize(PromptFiles.MAX_BYTES);
        assertThat(content.bytes()).isEqualTo(PromptFiles.MAX_BYTES + 10L);
    }

    @Test void redactionCoversCommonTokenShapes() {
        String text = "Authorization: Bearer abcdefghijklmnopqrstuvwxyz sk-abcdefghijklmnopqrstuvwx AKIAABCDEFGHIJKLMNOP xapp-1-ABCDEFGHIJ-123";
        String redacted = Redaction.apply(text, List.of());
        assertThat(redacted).startsWith("Authorization: Bearer " + Redaction.MASK)
                .doesNotContain("abcdefghijklmnopqrstuvwxyz").doesNotContain("sk-abc").doesNotContain("AKIAABCD").doesNotContain("xapp-1");
        assertThat(Redaction.apply("短值 abc 不替換", List.of("abc"))).contains("abc");
        assertThat(Redaction.apply(null, List.of())).isNull();
    }
}
