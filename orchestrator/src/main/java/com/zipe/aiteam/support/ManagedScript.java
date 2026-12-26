package com.zipe.aiteam.support;

import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;

/** 系統隨配置提供的腳本以檔名與內容識別，不受安裝目錄影響。 */
public final class ManagedScript {
    private static final Path HOME = Path.of("teams", "scripts");

    private ManagedScript() {}

    /** 不是 .../teams/scripts/ 下的既有檔案，或讀不到時，原樣回傳。 */
    public static String identity(String argument) {
        try {
            Path file = Path.of(argument);
            if (!file.isAbsolute() || file.getParent() == null || !file.getParent().endsWith(HOME)
                    || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return argument;
            return "teams/scripts/" + file.getFileName() + "@"
                    + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
        } catch (Exception unreadable) { return argument; }
    }
}
