package com.zipe.aiteam.flow;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.*;
import com.zipe.aiteam.review.AgentInquiry;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class AgentInquiryTest {
    static final ObjectMapper JSON=new ObjectMapper();

    private FlowRun run(boolean active) throws Exception {
        return run(active,false);
    }

    private FlowRun run(boolean active,boolean scoped) throws Exception {
        var d=JSON.createObjectNode().put("version",2).put("entry","n");
        var roles=d.putObject("roles");
        for (String id:List.of("owner","peer")) roles.putObject(id).put("name",id);
        d.putObject("nodes").putObject("n").put("kind","AGENT").put("role","owner").put("scope","READ_ONLY")
                .put("gate","REPORT").putArray("consultRoles").add("peer");
        var c=d.putObject("collaboration").put("consultPerVisit",1).put("consultPerTask",1).put("questionsPerRound",1);
        if (active) c.putObject("inquiry").put("enabled",true).put("purposeReview",scoped);
        d.withObject("/nodes").set("next",d.at("/nodes/n").deepCopy());
        var team=JSON.treeToValue(d,TeamDefinition.class);
        var assets=new HashMap<String,String>();
        AgentInquiry.pin(team,assets);
        return new FlowRun(new TeamDefinition.Snapshot("v1",team,"test",assets));
    }

    private ObjectNode report(String choice) {
        var report=JSON.createObjectNode();
        var q=report.putObject("inquiry").put("decision",choice).put("kind","STRATEGY").put("peer","peer").put("method","-");
        for (String field:List.of("claim","basis","assumptions","counter","capability","alternative","impact","recheck","question"))
            q.put(field,"evidence");
        q.putArray("coverage").addObject().put("locator","section").put("condition","rule").put("target","scope").put("reason","evidence");
        q.putArray("sources").add("goal");
        q.putArray("resolutions");
        return report;
    }

    @Test void sharedPurposeBindsDownstreamAndExpires() throws Exception {
        var f=run(true,true);
        var first=report("SUBMIT");
        assertNotNull(AgentInquiry.problem(f,first));
        var purpose=first.withObject("/inquiry").putObject("purpose");
        for (String k:List.of("project","outcome","scope","sources","challenge")) purpose.put(k,"verified");
        assertNull(AgentInquiry.problem(f,first));
        f.receipts.put("n",first);
        f.node="next";
        var second=report("SUBMIT");
        var version=JSON.readTree(AgentInquiry.schema(f,"{}")).at("/properties/inquiry/properties/purposeRevision/enum/0");
        assertTrue(version.isTextual());
        second.withObject("/inquiry").set("purposeRevision",version);
        assertNull(AgentInquiry.problem(f,second));
        assertTrue(AgentInquiry.reusable(f,second));
        purpose.put("scope","updated");
        assertNotNull(AgentInquiry.problem(f,second));
        assertFalse(AgentInquiry.reusable(f,second));
    }

    @Test void sameChallengeAndQuestionConsumeOneSlotOnly() throws Exception {
        var f=run(true,true);
        var node=f.snapshot.definition().nodes().get("n");
        var r=report("CHALLENGE");
        var p=r.withObject("/inquiry").putObject("purpose");
        for(String k:List.of("project","outcome","scope","sources","challenge")) p.put(k,"example");
        var q=r.putArray("consult").addObject().put("role","peer").put("question","evidence").put("why","review");
        assertEquals(0,JSON.readTree(AgentInquiry.schema(f,"{}")).at("/properties/inquiry/properties/resolutions/maxItems").asInt(-1));
        assertEquals(1,Consultation.parse(f,node,r).size());
        q.put("question","unrelated");
        assertThrows(Consultation.Format.class,()->Consultation.parse(f,node,r));
        q.put("question","evidence").put("role","other");
        assertThrows(Consultation.Format.class,()->Consultation.parse(f,node,r));
        q.put("role","peer");
        Consultation.begin(f,node,Consultation.parse(f,node,r),r);
        assertEquals(1,f.consultUsed);
        assertThrows(Consultation.Format.class,()->Consultation.parse(f,node,r));
    }

    @Test void snapshotOptInAndDialogue() throws Exception {
        String schema="{\"type\":\"object\",\"properties\":{},\"required\":[]}";
        var old=run(false);
        assertEquals(schema,AgentInquiry.schema(old,schema));
        assertEquals("",AgentInquiry.context(old));
        assertFalse(Consultation.requested(old,JSON.createObjectNode()));
        var f=run(true);
        assertTrue(JSON.readTree(AgentInquiry.schema(f,schema)).at("/properties/inquiry").isObject());
        assertTrue(Consultation.requested(f,JSON.createObjectNode()));
        f.dialogue=true;
        assertEquals(schema,AgentInquiry.schema(f,schema));
        assertFalse(AgentInquiry.rules(f).isBlank());
    }

    @Test void challengeUsesRealQuotaAndBindsEveryReply() throws Exception {
        var f=run(true);
        var node=f.snapshot.definition().nodes().get("n");
        var ask=report("CHALLENGE");
        var q=Consultation.parse(f,node,ask);
        assertEquals("peer",q.getFirst().role());
        var p=Consultation.begin(f,node,q,ask);
        Consultation.record(f,p,0,JSON.createObjectNode().put("answer","check source").put("confidence","LOW").put("evidence","section"));
        f.pendingConsult=null;
        assertThrows(Consultation.Format.class,()->Consultation.parse(f,node,ask));
        var reply=report("SUBMIT");
        assertTrue(Consultation.requested(f,reply));
        var match=java.util.regex.Pattern.compile("peer/[a-f0-9]{64}").matcher(AgentInquiry.context(f));
        assertTrue(match.find());
        reply.withArray("/inquiry/sources").add(match.group());
        var resolution=reply.withArray("/inquiry/resolutions").addObject().put("ref",match.group())
                .put("proof","source").put("recheck","compare").put("decision","ADOPT");
        assertNotNull(AgentInquiry.problem(f,reply));
        resolution.put("decision","CORRECT");
        assertFalse(Consultation.requested(f,reply));
        var restored=JSON.readValue(JSON.writeValueAsString(f),FlowRun.class);
        assertNull(AgentInquiry.problem(restored,reply));
        restored.visits.put("n",2);
        assertNotNull(AgentInquiry.problem(restored,reply));
        reply.withArray("/inquiry/resolutions").add(resolution.deepCopy());
        assertNotNull(AgentInquiry.problem(f,reply));
    }

    @Test void noUnauthorizedRouteOrUnboundClaims() throws Exception {
        var f=run(true);
        var node=f.snapshot.definition().nodes().get("n");
        var ask=report("CHALLENGE");
        for (String id:List.of("owner","unknown")) {
            ask.withObject("/inquiry").put("peer",id);
            assertThrows(Consultation.Format.class,()->Consultation.parse(f,node,ask));
        }
        var reply=report("SUBMIT");
        assertNull(AgentInquiry.problem(f,reply));
        assertTrue(AgentInquiry.reusable(f,reply));
        reply.withArray("/inquiry/sources").add("config/stale");
        assertFalse(AgentInquiry.reusable(f,reply));
        assertNotNull(AgentInquiry.problem(f,reply));
        f.receipts.put("prior",reply);
        assertTrue(AgentInquiry.context(f).contains("需重驗 prior"));
        reply.withArray("/inquiry/sources").remove(1);
        reply.withArray("/inquiry/coverage").removeAll();
        assertNotNull(AgentInquiry.problem(f,reply));
        assertEquals(Set.of("added","removed","edit"),AgentInquiry.changed(
                Map.of("removed","1","edit","1","keep","2"),Map.of("added","1","edit","2","keep","2")));
    }
}
