package com.zipe.aiteam.review;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zipe.aiteam.flow.TeamDefinition;
import java.nio.file.*;
import java.util.*;

/** Reuse a complete ordered rehearsal only while its original logs remain independently checkable. */
public final class RehearsalEvidence {
    private RehearsalEvidence() {}
    public interface Hash { String of(Path file) throws Exception; }

    public static boolean valid(Path file,String head,List<Map.Entry<String,TeamDefinition.Operation>> operations,Hash hash) {
        try {
            if (head==null || head.isBlank() || operations.isEmpty() || !Files.isRegularFile(file,LinkOption.NOFOLLOW_LINKS)
                    || Files.size(file)>65536 || !file.toRealPath().equals(file)) return false;
            var receipt=new ObjectMapper().readTree(file.toFile());
            var results=receipt.path("results");
            if (!head.equals(receipt.path("head").textValue()) || !results.isArray() || results.size()!=operations.size()) return false;
            Path run=null;
            for (int i=0;i<operations.size();i++) {
                var r=results.get(i);
                var id=operations.get(i).getKey();
                Path log=Path.of(r.path("log").asText());
                if (!id.equals(r.path("operation").textValue()) || !r.path("exitCode").isInt() || r.path("exitCode").intValue()!=0
                        || !log.getFileName().toString().equals(id+".log") || !file.getParent().equals(log.getParent().getParent())
                        || run!=null && !run.equals(log.getParent()) || !Files.isRegularFile(log,LinkOption.NOFOLLOW_LINKS)
                        || !log.toRealPath().equals(log) || !hash.of(log).equals(r.path("sha256").textValue())) return false;
                run=log.getParent();
            }
            return true;
        } catch(Exception unavailable) { return false; }
    }
}
