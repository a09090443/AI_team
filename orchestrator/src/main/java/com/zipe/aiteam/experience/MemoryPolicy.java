package com.zipe.aiteam.experience;

import com.zipe.aiteam.flow.TeamDefinition;
import java.util.Objects;

/** 釘在任務快照。未設定的舊配置不參與讀寫。 */
public record MemoryPolicy(boolean enabled, String projectId, boolean learning, boolean retrieval,
                           String extractorRole, String verifierRole, Integer topK, Integer maxQueries, Integer maxLearningRunsPerTask,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           Maintenance maintenance,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           LearningMode learningMode,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           Integer autoLearningRounds,
                           @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                           Boolean deliveryLearning) {
    public MemoryPolicy(boolean enabled, String projectId, boolean learning, boolean retrieval, String extractorRole,
                        String verifierRole,Integer topK,Integer maxQueries,Integer maxLearningRunsPerTask,
                        Maintenance maintenance,LearningMode learningMode,Integer autoLearningRounds) {
        this(enabled,projectId,learning,retrieval,extractorRole,verifierRole,topK,maxQueries,
                maxLearningRunsPerTask,maintenance,learningMode,autoLearningRounds,null);
    }

    boolean delivery() { return Boolean.TRUE.equals(deliveryLearning); }

    /** 只在建立新團隊快照時套用，既有快照缺值仍維持原行為。 */
    public static void applyDefaults(com.fasterxml.jackson.databind.JsonNode team) {
        if (team.path("experienceMemory") instanceof com.fasterxml.jackson.databind.node.ObjectNode memory
                && !memory.hasNonNull("deliveryLearning") && memory.path("enabled").asBoolean()
                && memory.path("learning").asBoolean() && memory.path("retrieval").asBoolean()
                && team.path("resources").path("enabled").asBoolean()) {
            memory.put("deliveryLearning",true);
        }
    }
    public MemoryPolicy(boolean enabled, String projectId, boolean learning, boolean retrieval, String extractorRole,
                        String verifierRole,Integer topK,Integer maxQueries,Integer maxLearningRunsPerTask,
                        Maintenance maintenance,LearningMode learningMode) {
        this(enabled,projectId,learning,retrieval,extractorRole,verifierRole,topK,maxQueries,
                maxLearningRunsPerTask,maintenance,learningMode,null);
    }

    int rounds() { return Objects.requireNonNullElse(autoLearningRounds,0); }

    boolean compatible(MemoryPolicy live) {
        // 新增額度不回填舊快照。舊任務仍可用原本的檢索、學習及已授權維護。
        return equals(live) || live!=null && equals(new MemoryPolicy(live.enabled,
                live.projectId,live.learning,live.retrieval,live.extractorRole,live.verifierRole,live.topK,
                live.maxQueries,live.maxLearningRunsPerTask,live.maintenance,live.learningMode,
                autoLearningRounds==null ? null : live.autoLearningRounds,
                deliveryLearning==null ? null : live.deliveryLearning));
    }
    public MemoryPolicy(boolean enabled, String projectId, boolean learning, boolean retrieval, String extractorRole,
                        String verifierRole, Integer topK, Integer maxQueries, Integer maxLearningRunsPerTask, Maintenance maintenance) {
        this(enabled,projectId,learning,retrieval,extractorRole,verifierRole,topK,maxQueries,maxLearningRunsPerTask,maintenance,null);
    }

    public enum LearningMode { LOW, BACKGROUND }
    boolean low() { return learningMode==LearningMode.LOW; }
    public MemoryPolicy(boolean enabled, String projectId, boolean learning, boolean retrieval, String extractorRole,
                        String verifierRole, Integer topK, Integer maxQueries, Integer maxLearningRunsPerTask) {
        this(enabled,projectId,learning,retrieval,extractorRole,verifierRole,topK,maxQueries,maxLearningRunsPerTask,null,null);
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

    int runs() { return Objects.requireNonNullElse(maxLearningRunsPerTask, low()?0:6); }
    int limit() { return Objects.requireNonNullElse(topK, low()?1:3); }
    int queries() { return Objects.requireNonNullElse(maxQueries, low()?0:3); }

    public static void validate(TeamDefinition d) {
        var p = d.experienceMemory();
        if (p == null || !p.enabled) return;
        if (p.delivery() && (!p.learning || !p.retrieval || d.resources()==null || !d.resources().enabled()))
            throw new IllegalArgumentException("deliveryLearning 需要 learning、retrieval 與 resources.enabled");
        if (p.rounds()<0 || p.rounds()>2 || p.rounds()>0 && (!p.learning || !p.retrieval))
            throw new IllegalArgumentException("autoLearningRounds 限 0～2，啟用時須同時開啟 learning 和 retrieval");
        if (p.projectId == null || !p.projectId.matches("[a-zA-Z0-9._-]{1,80}")
                || (p.runs() < 2 && !(p.low() && p.runs()==0)) || p.runs() > 12 || p.limit() < 1 || p.limit() > 5 || p.queries() < 0 || p.queries() > 5)
            throw new IllegalArgumentException("experienceMemory 需 projectId、topK 1..5、maxQueries 0..5、maxLearningRunsPerTask 2..12（LOW 亦可為 0）");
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
