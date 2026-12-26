package com.zipe.aiteam.experience;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.util.*;
import static com.zipe.aiteam.experience.ProjectMemory.*;

/** 兩回合共用同一份收據。審查依提案序號綁定，不能自行增加未受審的經驗。 */
final class LearningBatch {
    static final String EXTRACT="""
        {"type":"object","additionalProperties":false,"properties":{
          "evidence":{"type":"string"},"items":{"type":"array","maxItems":5,"items":{
          "type":"object","additionalProperties":false,"properties":{
          "category":{"type":"string"},"title":{"type":"string"},"conditions":{"type":"string"},
          "limitations":{"type":"string"},"lesson":{"type":"string"},"reuse":{"type":"boolean"},"events":{"type":"array","maxItems":96,"items":{"type":"string"}}},
          "required":["category","title","conditions","limitations","lesson","reuse","events"]}}},
          "required":["evidence","items"]}
        """;
    static final String REVIEW="""
        {"type":"object","additionalProperties":false,"properties":{
          "evidence":{"type":"string"},
          "coverage":{"type":"array","maxItems":96,"items":{"type":"object","additionalProperties":false,
          "properties":{"events":{"type":"array","maxItems":96,"items":{"type":"string"}},"topic":{"type":"string"},
          "reason":{"type":"string"},"query":{"type":"string"},"index":{"type":"integer"},"existingId":{"type":"string"},
          "status":{"type":"string","enum":["NEW","EXISTING","SKIP","UNCERTAIN","MISSING"]}},
          "required":["events","topic","reason","query","index","existingId","status"]}},
          "decisions":{"type":"array","maxItems":5,"items":{
          "type":"object","additionalProperties":false,"properties":{"index":{"type":"integer"},
          "approved":{"type":"boolean"},"reason":{"type":"string"},"query":{"type":"string"},
          "resolves":{"type":"array","maxItems":10,"items":{"type":"string"}}},
          "required":["index","approved","reason","query","resolves"]}},
          "gaps":{"type":"array","maxItems":5,"items":{"type":"object","additionalProperties":false,
          "properties":{"topic":{"type":"string"},"evidence":{"type":"string"},
          "priority":{"type":"string","enum":["HIGH","NORMAL"]},"query":{"type":"string"}},
          "required":["topic","evidence","priority","query"]}},
          "omissions":{"type":"string"},"confirmedUsage":{"type":"array","items":{"type":"integer"}}},
          "required":["evidence","coverage","decisions","omissions","gaps","confirmedUsage"]}
        """;
    static String propose(MemoryPolicy policy) {
        return PROPOSE+(policy.delivery() ? "交付回饋只作候選。若已解決，提取可重驗的環境前提、使用動作及成功證據，未驗證不得寫成成功。" : "");
    }

    static String check(MemoryPolicy policy) {
        return CHECK+(policy.delivery() ? "交付經驗須核對同版獨立收據是否涵蓋所稱的使用動作，只有回饋、建置或服務健康不得認定功能可用。" : "");
    }

    static final String PROPOSE=LearningEvents.PLAN+"列出 0 到 5 筆可分別搜尋的做法，每項只寫一個主題，不重複既有經驗。無新知識時 items=[]。"
            +"逐項檢查自主排錯、歷史產物重用及驗收。若有跨任務比對證據，將歷史產物重用單獨提取，reuse=true，"
            +"說明先找受阻任務可用成果、核對權限與需求、逐檔比對並獨立重驗，無證據不得聲稱已重用。其他主題 reuse=false。";
    static final String CHECK=LearningEvents.CHECK+"依 items 的零起算 index 每筆獨立判定一次，重複既有做法、聲稱未證實的來源或重用卻未標 reuse 時拒絕。"
            +"另核對是否遺漏自主排錯、重用及其他成功策略，在 omissions 寫出缺項與證據或無遺漏理由，不能自行核准新提案。"
            +"gaps 只列有證據且仍未涵蓋的可重用策略（含遭退回仍須補正者），每項 topic、evidence、priority、query，無則 []。"
            +"每筆 decision 的 query 用未來使用者會問的不同措辭，保留辨識主題的關鍵詞，禁止貼標題或識別碼。"
            +"resolves 只填本項確實解決的待補 id，無則 []。各字串最多 160 字。";
    static final String BOUNDS="純文件收據本身不證明來源。另列的系統跨任務比對已重讀同專案同頻道的工具執行收據、"
            +"原檔 SHA-256 與本次 Git 變更檔，證明所列內容一致。配合採用紀錄及交接判斷重用，不推論複製方式、工時或其他任務已授權。";
    static final List<String> FIELDS=List.of("category","title","conditions","limitations","lesson");

    static String checked(ProjectMemory memory,JsonNode value,int limit) {
        if (!value.isTextual() || value.asText().isBlank() || value.asText().length()>limit
                || !memory.clean(value.asText()).equals(value.asText())) throw new IllegalArgumentException("經驗內容不合規");
        return value.asText().strip();
    }

    static ObjectNode drafts(ProjectMemory memory,JsonNode raw,JsonNode links,int limit) {
        var items=raw.path("items");
        if (!items.isArray() || items.size()>5) throw new IllegalArgumentException("經驗提案格式或數量不符");
        var out=JSON.createObjectNode().put("evidence",raw.path("evidence").asText());
        var clean=out.putArray("items");
        for (var item:items) {
            if (!item.path("reuse").isBoolean()) throw new IllegalArgumentException("缺重用標記");
            var value=clean.addObject().put("reuse",item.path("reuse").booleanValue());
            if (item.has("events")) value.set("events",LearningEvents.ids(memory,item.path("events")));
            for (String field:FIELDS) value.put(field,checked(memory,item.path(field),limit));
        }
        out.put("trace",digest(links.toString()));
        return out;
    }

    static ObjectNode review(ProjectMemory memory,JsonNode raw,int count,int limit) {
        var rows=raw.path("decisions");
        if (!rows.isArray() || rows.size()!=count || count>5 || !raw.path("confirmedUsage").isArray())
            throw new IllegalArgumentException("逐筆審查數量不符");
        var out=JSON.createObjectNode().put("evidence",raw.path("evidence").asText())
            .put("omissions",checked(memory,raw.path("omissions"),limit));
        if (raw.has("coverage")) out.set("coverage",LearningEvents.normalize(memory,raw.path("coverage")));
        var ordered=new ObjectNode[count];
        if (raw.has("gaps")) {
            var gaps=raw.path("gaps");
            if (!gaps.isArray() || gaps.size()>5) throw new IllegalArgumentException("缺項格式錯誤");
            var clean=out.putArray("gaps");
            for (var gap:gaps) {
                var priority=gap.path("priority").asText();
                if (!Set.of("HIGH","NORMAL").contains(priority)) throw new IllegalArgumentException("缺項優先級錯誤");
                var item=clean.addObject().put("priority",priority);
                for (var field:List.of("topic","evidence","query")) item.put(field,checked(memory,gap.path(field),160));
                item.put("id",digest(item.path("topic").asText()).substring(0,16));
            }
        }
        for (var row:rows) {
            var index=row.path("index");
            int n=index.asInt(-1);
            if (!index.isIntegralNumber() || !index.canConvertToInt() || n<0 || n>=count
                    || ordered[n]!=null || !row.path("approved").isBoolean())
                throw new IllegalArgumentException("審查序號或結果不符");
            ordered[n]=JSON.createObjectNode().put("index",n).put("approved",row.path("approved").booleanValue())
                .put("reason",checked(memory,row.path("reason"),limit));
            if (raw.has("gaps")) {
                var ids=row.path("resolves");
                if (!ids.isArray() || ids.size()>10) throw new IllegalArgumentException("缺項對應錯誤");
                var resolved=ordered[n].put("query",checked(memory,row.path("query"),160)).putArray("resolves");
                for (var id:ids) resolved.add(checked(memory,id,64));
            }
        }
        out.set("decisions",JSON.valueToTree(ordered));
        var ids=out.putArray("confirmedUsage");
        for (var id:raw.path("confirmedUsage")) if (id.isIntegralNumber() && ids.size()<5) ids.add(id);
        return out;
    }
}
