package com.zipe.aiteam.experience;

import com.zipe.aiteam.flow.TeamDefinition;
import java.util.Objects;

/** 釘在任務快照。未設定的舊配置不參與讀寫。 */
public record MemoryPolicy(boolean enabled, String projectId, boolean learning, boolean retrieval,
                           String extractorRole, String verifierRole, Integer topK, Integer maxQueries, Integer maxLearningRunsPerTask,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           Maintenance maintenance) {
    public MemoryPolicy(boolean enabled, String projectId, boolean learning, boolean retrieval, String extractorRole,
                        String verifierRole, Integer topK, Integer maxQueries, Integer maxLearningRunsPerTask) {
        this(enabled,projectId,learning,retrieval,extractorRole,verifierRole,topK,maxQueries,maxLearningRunsPerTask,null);
    }

    public record Maintenance(boolean enabled, Integer candidateDays, Integer verifiedDays, Integer staleDays,
                              Integer rejectedDays, Integer supersededDays, Integer retiredDays, Integer archivedDays,
                              Integer maxJobsPerDay) {
        int days(String state) {
            return switch (state) {
                case "CANDIDATE" -> Objects.requireNonNullElse(candidateDays,30);
                case "VERIFIED" -> Objects.requireNonNullElse(verifiedDays,90);
                case "STALE", "DISPUTED" -> Objects.requireNonNullElse(staleDays,30);
                case "REJECTED" -> Objects.requireNonNullElse(rejectedDays,30);
                case "SUPERSEDED" -> Objects.requireNonNullElse(supersededDays,90);
                case "RETIRED" -> Objects.requireNonNullElse(retiredDays,180);
                case "ARCHIVED" -> Objects.requireNonNullElse(archivedDays,365);
                default -> throw new IllegalArgumentException("未知經驗狀態");
            };
        }
        int daily() { return Objects.requireNonNullElse(maxJobsPerDay,5); }
    }

    boolean maintain() { return enabled && maintenance!=null && maintenance.enabled(); }

    int runs() { return Objects.requireNonNullElse(maxLearningRunsPerTask, 6); }
    int limit() { return Objects.requireNonNullElse(topK, 3); }
    int queries() { return Objects.requireNonNullElse(maxQueries, 3); }

    public static void validate(TeamDefinition d) {
        var p = d.experienceMemory();
        if (p == null || !p.enabled) return;
        if (p.projectId == null || !p.projectId.matches("[a-zA-Z0-9._-]{1,80}")
                || p.runs() < 2 || p.runs() > 12 || p.limit() < 1 || p.limit() > 5 || p.queries() < 0 || p.queries() > 5)
            throw new IllegalArgumentException("experienceMemory 需 projectId、topK 1..5、maxQueries 0..5、maxLearningRunsPerTask 2..12");
        if (p.maintain()) {
            if (!p.learning || p.maintenance.daily()<1 || p.maintenance.daily()>50)
                throw new IllegalArgumentException("維護需要 learning 且每日工作上限為 1..50");
            for (String state : java.util.List.of("CANDIDATE","VERIFIED","STALE","REJECTED","SUPERSEDED","RETIRED","ARCHIVED"))
                if (p.maintenance.days(state)<1 || p.maintenance.days(state)>3650)
                    throw new IllegalArgumentException("經驗保存天數限 1..3650");
        }
        if (p.learning && (p.extractorRole == null || p.verifierRole == null
                || !d.roles().containsKey(p.extractorRole) || !d.roles().containsKey(p.verifierRole)
                || p.extractorRole.equals(p.verifierRole)))
            throw new IllegalArgumentException("experienceMemory 學習須指定兩個不同的既有角色");
    }
}
