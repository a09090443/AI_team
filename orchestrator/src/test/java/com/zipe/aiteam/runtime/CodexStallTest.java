package com.zipe.aiteam.runtime;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/** 依 2026-12-05 ubuntu-dev 上卡住的 rollout（12:48:52 reasoning 後無下文）的事件形狀撰寫。 */
class CodexStallTest {
    @TempDir Path tmp;
    static final long MIN = Duration.ofMinutes(1).toNanos();
    static final String THREAD = "01a2463f-b3ad-72e3-b3af-4addb5a405fd";

    static final String STARTED = "{\"type\":\"thread.started\",\"thread_id\":\"" + THREAD + "\"}\n{\"type\":\"turn.started\"}\n";
    static final String CMD_OPEN = "{\"type\":\"item.started\",\"item\":{\"id\":\"item_1\",\"type\":\"command_execution\",\"status\":\"in_progress\"}}\n";
    static final String CMD_DONE = "{\"type\":\"item.completed\",\"item\":{\"id\":\"item_1\",\"type\":\"command_execution\",\"status\":\"completed\",\"exit_code\":0}}\n";

    static String rollout(String... types) {
        StringBuilder out = new StringBuilder();
        for (String type : types) {
            String[] p = type.split(":");
            out.append("{\"timestamp\":\"2026-12-05T12:48:52Z\",\"type\":\"").append(p[0])
                    .append("\",\"payload\":{\"type\":\"").append(p[1]).append("\"}}\n");
        }
        return out.toString();
    }

    @Test void noEventsAfterReasoningIsStalledOnlyAfterThreshold() throws Exception {
        Path stdout = Files.writeString(tmp.resolve("deploy.codex.jsonl"), STARTED + CMD_OPEN + CMD_DONE);
        Path session = tmp.resolve(".codex/sessions/2026/12/05/rollout-2026-12-05T12-48-29-" + THREAD + ".jsonl");
        Files.createDirectories(session.getParent());
        Files.writeString(session, rollout("event_msg:task_started", "response_item:reasoning"));
        CodexStall stall = new CodexStall(stdout, tmp.resolve(".codex"), Duration.ofMinutes(12), 0);
        assertThat(stall.stalled(0)).isFalse();
        assertThat(stall.stalled(11 * MIN)).isFalse();
        assertThat(stall.stalled(12 * MIN)).as("事件流與 session 紀錄 12 分鐘都沒變").isTrue();
    }

    @Test void anyGrowthOfStdoutOrSessionRecordResetsTheClock() throws Exception {
        Path stdout = Files.writeString(tmp.resolve("deploy.codex.jsonl"), STARTED);
        Path session = tmp.resolve(".codex/sessions/2026/12/05/rollout-x-" + THREAD + ".jsonl");
        Files.createDirectories(session.getParent());
        Files.writeString(session, rollout("event_msg:task_started"));
        CodexStall stall = new CodexStall(stdout, tmp.resolve(".codex"), Duration.ofMinutes(12), 0);
        assertThat(stall.stalled(0)).isFalse();
        Files.writeString(session, rollout("event_msg:task_started", "response_item:reasoning"));
        assertThat(stall.stalled(10 * MIN)).isFalse();
        assertThat(stall.stalled(21 * MIN)).as("紀錄在第 10 分鐘還有寫入").isFalse();
        assertThat(stall.stalled(22 * MIN)).isTrue();
    }

    @Test void longRunningCommandIsNotAStall() throws Exception {
        Path stdout = Files.writeString(tmp.resolve("deploy.codex.jsonl"), STARTED + CMD_OPEN);
        CodexStall stall = new CodexStall(stdout, tmp.resolve(".codex"), Duration.ofMinutes(12), 0);
        stall.stalled(0);
        assertThat(stall.stalled(40 * MIN)).as("gradle 建置等長指令執行中").isFalse();
        assertThat(CodexStall.hasOpenItem(STARTED + CMD_OPEN)).isTrue();
        assertThat(CodexStall.hasOpenItem(STARTED + CMD_OPEN + CMD_DONE)).isFalse();
    }

    @Test void zeroThresholdDisables() throws Exception {
        Path stdout = Files.writeString(tmp.resolve("deploy.codex.jsonl"), STARTED);
        CodexStall stall = new CodexStall(stdout, tmp.resolve(".codex"), Duration.ZERO, 0);
        assertThat(stall.stalled(600 * MIN)).isFalse();
    }

    @Test void sessionEndingInModelOutputWithoutCompletionIsStalled() {
        assertThat(CodexStall.endsInStalledTurn(List.of(rollout("event_msg:task_started", "response_item:message",
                "response_item:custom_tool_call", "response_item:custom_tool_call_output", "response_item:reasoning").split("\n")))).isTrue();
        assertThat(CodexStall.endsInStalledTurn(List.of(rollout("event_msg:task_started", "response_item:reasoning",
                "response_item:message", "event_msg:task_complete").split("\n")))).as("正常完成").isFalse();
        assertThat(CodexStall.endsInStalledTurn(List.of(rollout("event_msg:task_started", "response_item:reasoning",
                "response_item:custom_tool_call").split("\n")))).as("中止在執行中的指令").isFalse();
    }

    @Test void stalledSessionRequiresIdleTranscript() throws Exception {
        Path session = Files.writeString(tmp.resolve("rollout.jsonl"), rollout("event_msg:task_started", "response_item:reasoning"));
        Instant now = Instant.parse("2026-12-05T13:01:00Z");
        Files.setLastModifiedTime(session, FileTime.from(now.minus(Duration.ofMinutes(12))));
        assertThat(CodexStall.stalledSession(Optional.of(session), Duration.ofMinutes(12), now)).isTrue();
        Files.setLastModifiedTime(session, FileTime.from(now.minus(Duration.ofMinutes(2))));
        assertThat(CodexStall.stalledSession(Optional.of(session), Duration.ofMinutes(12), now))
                .as("時限剛好砍在模型輸出當下，照常接回").isFalse();
        assertThat(CodexStall.stalledSession(Optional.of(session), Duration.ZERO, now)).isFalse();
        assertThat(CodexStall.stalledSession(Optional.empty(), Duration.ofMinutes(12), now)).isFalse();
    }
}
