package com.zipe.aiteam.monitor;

import java.util.*;

/** Enrich a chronologically ordered slice, without ever guessing ownership from actor names. */
final class QualityEvidence {
    private QualityEvidence() {}
    private record Version(Object task,Object revision,Object baseline,Object head) {}
    private record Item(Object task,Object revision,Object baseline,Object node) {}
    private static Item item(Map<String,Object> r) {
        return new Item(r.get("task"),r.get("revision"),r.get("baseline"),r.get("node"));
    }
    static void link(List<Map<String,Object>> rows) {
        var authors=new HashMap<Version,List<Map<String,Object>>>();
        var pending=new HashMap<Item,Map<String,Object>>();
        var first=new HashMap<Item,Map<String,Object>>();
        for (var r:rows) {
            if (!"STAGE".equals(r.get("kind")) || r.get("event")==null) continue;
            var key=item(r);
            var version=new Version(key.task,key.revision,key.baseline,r.get("head"));
            boolean accepted="ACCEPTED".equals(r.get("event"));
            if (!"CONSULT".equals(r.get("event"))) {
                var initial=first.computeIfAbsent(key,k->r);
                initial.put("lastAccepted",accepted);
                initial.put("firstAccepted","ACCEPTED".equals(initial.get("event")) &&
                        Objects.equals(initial.get("visit"),1));
            }
            if (version.head==null || version.baseline==null || version.revision==null) continue;
            if ("IMPLEMENTATION".equals(r.get("gate"))) {
                var original=pending.get(key);
                if (original!=null && Objects.equals(original.get("head"),r.get("beforeHead"))) {
                    r.put("repairOf",original.get("id"));
                    if (accepted && !Objects.equals(original.get("head"),version.head)) {
                        original.put("reworked",true);
                        pending.remove(key);
                    }
                }
                if (accepted) authors.computeIfAbsent(version,k->new ArrayList<>()).add(r);
            } else if ("VERIFICATION".equals(r.get("gate")) || "REVIEW".equals(r.get("gate"))) {
                var candidates=authors.getOrDefault(version,List.of());
                if (candidates.size()!=1) continue;
                var work=candidates.getFirst();
                if (Objects.equals(work.get("role"),r.get("role"))) continue;
                if ("FINDING".equals(r.get("category"))) {
                    work.put("finding",r.get("id"));
                    r.put("subject",work.get("id"));
                    pending.put(item(work),work);
                } else if (accepted && ((Number)r.getOrDefault("independent",0)).intValue()==1) {
                    work.put("verified",r.get("id"));
                    pending.remove(item(work));
                }
            }
        }
        var eligible=new HashMap<Item,Map<String,Object>>();
        for (var r:rows) {
            if (r.containsKey("verified") || r.containsKey("reworked")) {
                var owner=eligible.computeIfAbsent(item(r),k->r);
                owner.put("judged",true);
                if (r.containsKey("reworked")) owner.put("qualityRework",true);
                owner.put("finalVerified",r.containsKey("verified")&&!r.containsKey("reworked"));
            }
        }
    }
}
