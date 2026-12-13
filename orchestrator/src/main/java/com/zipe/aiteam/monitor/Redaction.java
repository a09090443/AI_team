package com.zipe.aiteam.monitor;

import java.util.List;
import java.util.regex.Pattern;

/**
 * 監控頁顯示提示詞、輸入檔前的遮蔽。提示與輸入本來就不該含憑證，這是防止誤貼時外洩的保險：
 * 常見 token 樣式，加上服務實際持有的秘密值（如 GitHub token）逐字替換。
 */
public final class Redaction {
    static final String MASK = "***已遮蔽***";
    private static final List<Pattern> PATTERNS = List.of(
            Pattern.compile("xox[abpers]-[A-Za-z0-9-]{10,}"),
            Pattern.compile("xapp-[A-Za-z0-9-]{10,}"),
            Pattern.compile("gh[pousr]_[A-Za-z0-9]{20,}"),
            Pattern.compile("github_pat_[A-Za-z0-9_]{20,}"),
            Pattern.compile("sk-[A-Za-z0-9_-]{20,}"),
            Pattern.compile("AKIA[0-9A-Z]{16}"),
            Pattern.compile("(?i)(bearer\\s+)[A-Za-z0-9._~+/=-]{16,}"),
            Pattern.compile("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z ]*PRIVATE KEY-----"));

    private Redaction() {}

    public static String apply(String text, List<String> secrets) {
        if (text == null) return null;
        String result = text;
        for (String secret : secrets)
            if (secret != null && secret.length() >= 8) result = result.replace(secret, MASK);
        for (Pattern pattern : PATTERNS) {
            result = pattern.pattern().startsWith("(?i)(bearer")
                    ? pattern.matcher(result).replaceAll("$1" + MASK)
                    : pattern.matcher(result).replaceAll(MASK);
        }
        return result;
    }
}
