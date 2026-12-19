package com.zipe.aiteam.monitor;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.net.*;
import java.time.Instant;
import java.util.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.http.HttpStatus;

/** Only fixed, operator-configured local summary ports. Never forward a request path or headers. */
@RestController
@ConditionalOnWebApplication
public class MetricsProjects {
    private final MetricsController metrics;
    private static final ObjectMapper JSON=new ObjectMapper();
    public MetricsProjects(MetricsController metrics) { this.metrics=metrics; }
    public record Group(String role,String node,String runtime,String model,String effort,String kind) {}
    public record Total(Group key,int calls,int ended,int ok,int known,long tokens,int timed,long ms,
                        int priced,double usd,int estimated,double estimateUsd,int items,int first,int judged,int rework) {}
    public record Summary(boolean truncated,List<Total> rows) {}
    public record Project(String name,Summary summary) {}

    @SuppressWarnings("unchecked")
    Summary summarize(int days) {
        if (!Set.of(0,7,30,90).contains(days)) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        var data=metrics.metrics(null);
        var groups=new LinkedHashMap<Group,List<Map<String,Object>>>();
        var since=Instant.now().minusSeconds(days*86400L);
        for (var r:(List<Map<String,Object>>)data.get("calls")) {
            if (days!=0 && Instant.parse((String)r.get("at")).isBefore(since)) continue;
            var key=new Group((String)r.get("role"),(String)r.get("node"),(String)r.get("runtime"),
                    (String)r.get("model"),(String)r.get("effort"),(String)r.get("kind"));
            groups.computeIfAbsent(key,k->new ArrayList<>()).add(r);
        }
        var totals=new ArrayList<Total>();
        groups.forEach((k,rows)->{
            int ended=0,ok=0,known=0,timed=0,priced=0,estimated=0,items=0,first=0,judged=0,rework=0;
            long tokens=0,ms=0;
            double usd=0,estimateUsd=0;
            for (var r:rows) {
                if (Set.of("OK","ERROR","TIMEOUT","CANCELLED","INTERRUPTED").contains(r.get("status"))) ended++;
                if ("OK".equals(r.get("status"))) ok++;
                if (r.get("inp") instanceof Number i && r.get("outp") instanceof Number o) {
                    known++;tokens+=i.longValue()+o.longValue();
                }
                if (r.get("ms") instanceof Number n) { timed++; ms+=n.longValue(); }
                if (r.get("cost") instanceof Number n) { priced++; usd+=n.doubleValue(); }
                if (r.get("estimate") instanceof Number n) { estimated++; estimateUsd+=n.doubleValue(); }
                if (r.containsKey("firstAccepted")) items++;
                if (Boolean.TRUE.equals(r.get("firstAccepted"))) first++;
                if (Boolean.TRUE.equals(r.get("judged"))) judged++;
                if (Boolean.TRUE.equals(r.get("qualityRework"))) rework++;
            }
            totals.add(new Total(k,rows.size(),ended,ok,known,tokens,timed,ms,priced,usd,estimated,estimateUsd,items,first,judged,rework));
        });
        return new Summary(Boolean.TRUE.equals(data.get("truncated")),totals);
    }

    @GetMapping("/monitor/api/metrics/summary")
    public Summary share(@RequestParam(defaultValue="30") int days) {
        if (!Boolean.parseBoolean(System.getenv("AI_TEAM_METRICS_SHARE")))
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return summarize(days);
    }

    @GetMapping("/monitor/api/metrics/projects")
    public List<Project> projects(@RequestParam(defaultValue="30") int days) {
        var result=new ArrayList<Project>();
        result.add(new Project(System.getenv().getOrDefault("AI_TEAM_INSTANCE","本機"),summarize(days)));
        String config=System.getenv().getOrDefault("AI_TEAM_METRICS_PEERS","");
        for (String peer:config.split(",")) {
            if (peer.isBlank()) continue;
            if (result.size()>8 || !peer.matches("[a-zA-Z0-9_-]{1,48}:[0-9]{4,5}"))
                throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            String[] fields=peer.split(":");
            int port=Integer.parseInt(fields[1]);
            if (port<1024 || port>65535) throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE);
            Summary summary=null;
            try {
                URI uri=URI.create("http://127.0.0.1:"+port+"/monitor/api/metrics/summary?days="+days);
                var conn=(HttpURLConnection)uri.toURL().openConnection(Proxy.NO_PROXY);
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(500);
                conn.setReadTimeout(2000);
                try (var in=conn.getInputStream()) {
                    byte[] body=in.readNBytes(2_000_001);
                    if (conn.getResponseCode()==200 && body.length<=2_000_000)
                        summary=JSON.readValue(body,Summary.class);
                } finally { conn.disconnect(); }
            } catch (Exception unavailable) { /* Missing peers are visible, never counted as zero. */ }
            result.add(new Project(fields[0],summary));
        }
        return result;
    }
}
