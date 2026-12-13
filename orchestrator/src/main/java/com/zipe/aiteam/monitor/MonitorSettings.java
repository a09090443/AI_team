package com.zipe.aiteam.monitor;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

/**
 * 唯讀監控頁的啟動開關。
 *
 * <p>預設關閉：application.yml 維持 {@code web-application-type: none}，不開任何 HTTP port。
 * {@code AI_TEAM_MONITOR_ENABLED=true} 時才附加命令列參數切成 servlet；命令列優先於設定檔與環境變數，
 * 所以 {@code server.address} 固定是 127.0.0.1，無法經由其他設定改成對外開放。</p>
 */
public final class MonitorSettings {
    public static final String ENABLED = "AI_TEAM_MONITOR_ENABLED";
    public static final String PORT = "AI_TEAM_MONITOR_PORT";
    public static final int DEFAULT_PORT = 8787;
    public static final String ADDRESS = "127.0.0.1";

    private MonitorSettings() {}

    public static boolean enabled(Function<String, String> env) {
        return "true".equalsIgnoreCase(trim(env.apply(ENABLED)));
    }

    public static int port(Function<String, String> env) {
        String raw = trim(env.apply(PORT));
        if (raw.isEmpty()) return DEFAULT_PORT;
        if (!raw.matches("[0-9]{4,5}")) throw new IllegalArgumentException(PORT + " 必須是 1024–65535 的數字");
        int port = Integer.parseInt(raw);
        if (port < 1024 || port > 65535) throw new IllegalArgumentException(PORT + " 必須是 1024–65535 的數字");
        return port;
    }

    /** 回傳實際交給 Spring 的參數；未啟用時原樣回傳。 */
    public static String[] apply(String[] args, Function<String, String> env) {
        if (!enabled(env)) return args;
        List<String> result = new ArrayList<>(Arrays.asList(args));
        result.add("--spring.main.web-application-type=servlet");
        result.add("--server.address=" + ADDRESS);
        result.add("--server.port=" + port(env));
        return result.toArray(String[]::new);
    }

    private static String trim(String value) { return value == null ? "" : value.trim(); }
}
