package com.zipe.aiteam.store;

import java.util.function.Function;

/** 一個程序只使用一種後端。PostgreSQL 由離線管理工具建庫。 */
public final class DatabaseSettings {
    private DatabaseSettings() {}

    public static void configure(Function<String,String> env) {
        String type = env.apply("AI_TEAM_DB_TYPE");
        if (type == null || type.equals("sqlite")) return;
        if (!type.equals("postgresql")) throw new IllegalArgumentException("無效的 AI_TEAM_DB_TYPE");
        String host = required(env,"HOST");
        String name = required(env,"NAME");
        int port = Integer.parseInt(java.util.Objects.requireNonNullElse(env.apply("AI_TEAM_DB_PORT"),"5432"));
        if (!host.matches("[A-Za-z0-9.-]+") || !name.matches("[A-Za-z0-9_-]+") || port<1 || port>65535)
            throw new IllegalArgumentException("PostgreSQL 連線設定無效");
        String mode = host.equals("127.0.0.1") ? "prefer" : "verify-full";
        System.setProperty("spring.datasource.url","jdbc:postgresql://"+host+":"+port+"/"+name+"?sslmode="+mode);
        System.setProperty("spring.datasource.driver-class-name","org.postgresql.Driver");
        System.setProperty("spring.datasource.username",required(env,"USERNAME"));
        required(env,"PASSWORD");
        System.setProperty("spring.datasource.password","${AI_TEAM_DB_PASSWORD}");
        System.setProperty("spring.sql.init.mode","never");
    }

    private static String required(Function<String,String> env,String key) {
        String value = env.apply("AI_TEAM_DB_"+key);
        if (value == null || value.isBlank()) throw new IllegalArgumentException("缺少 AI_TEAM_DB_"+key);
        return value;
    }
}
