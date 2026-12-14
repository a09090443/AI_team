package com.zipe.aiteam.monitor;

import java.util.*;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class QualityEvidenceTest {
    private Map<String,Object> row(String id,String gate,String head,String event) {
        Map<String,Object> m=new HashMap<>(Map.of("id",id,"gate",gate,"node",gate,"head",head,
                "event",event,"role",gate,"kind","STAGE","revision","r","task","1","baseline","base"));
        m.put("visit",1);
        return m;
    }

    @Test void reworkRequiresSameVersionFindingChangeAndIndependentRecheck() {
        var build=row("1","IMPLEMENTATION","a","ACCEPTED");
        var qa=row("2","VERIFICATION","a","BLOCKED");
        qa.put("category","FINDING");
        var repair=row("3","IMPLEMENTATION","b","ACCEPTED");
        repair.put("beforeHead","a");
        var check=row("4","VERIFICATION","b","ACCEPTED");
        check.put("independent",1);
        QualityEvidence.link(List.of(build,qa,repair,check));
        assertThat(build).containsEntry("qualityRework",true).containsEntry("finalVerified",true);
        assertThat(qa).doesNotContainKey("qualityRework");
        assertThat(repair).containsEntry("repairOf","1");
        assertThat(check).doesNotContainKey("qualityRework");
    }

    @Test void ambiguousOwnershipAndDifferentBaselinesAreNotAttributed() {
        var a=row("1","IMPLEMENTATION","a","ACCEPTED");
        var b=row("2","IMPLEMENTATION","a","ACCEPTED");
        var qa=row("3","VERIFICATION","a","BLOCKED");
        qa.put("category","FINDING");
        QualityEvidence.link(List.of(a,b,qa));
        assertThat(qa).doesNotContainKey("subject");
        qa.put("baseline","new");
        QualityEvidence.link(List.of(a,qa));
        assertThat(qa).doesNotContainKey("subject");
    }
}
