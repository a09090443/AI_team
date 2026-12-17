package com.zipe.management;

import static com.zipe.management.Center.*;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.web.context.request.async.DeferredResult;

@RestController
@RequestMapping("/api")
public class Registry {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Access access;
    private final List<SseEmitter> listeners=new CopyOnWriteArrayList<>();
    private final Map<String,Pending> polls=new HashMap<>();
    private record Pending(Agent agent,String generation,DeferredResult<Object> result) {}
    public Registry(JdbcTemplate db,TransactionTemplate tx,Access access) {
        this.db=db; this.tx=tx; this.access=access;
    }
    private synchronized <T> T atomic(Supplier<T> action) { return tx.execute(status->action.get()); }
    private static long now() { return System.currentTimeMillis()/1000; }
    private static void allow(boolean condition) {
        if (!condition) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
    }
    private static String newId() { return UUID.randomUUID().toString(); }
    private void audit(String actor,String id,String event,String job) {
        db.update("INSERT INTO management_audit VALUES(?,?,?,?,?,?)",newId(),now(),actor,id,event,job);
    }
    private boolean blocked(String fingerprint) {
        return db.queryForObject("SELECT count(*) FROM blocked_cert WHERE fingerprint=?",Integer.class,fingerprint)>0;
    }
    private Map<String,Object> current(Agent a) {
        var rows=db.queryForList("SELECT * FROM instance_state WHERE id=? AND fingerprint=?",a.id(),a.fingerprint());
        return rows.isEmpty()?null:rows.getFirst();
    }
    private Map<String,Object> active(Agent a,String generation) {
        var s=current(a);
        allow(s!=null && generation!=null && generation.equals(s.get("generation")) &&
            !blocked(a.fingerprint()) && a.equals(access.read().find(a.id())) && "ONLINE".equals(status(s)));
        return s;
    }
    private static String status(Map<String,Object> row) {
        if (!"ONLINE".equals(row.get("state"))) return row.get("state").toString();
        long age=now()-((Number)row.get("last_seen")).longValue();
        return age>=180?"OFFLINE":age>=90?"STALE":"ONLINE";
    }
    private static Set<String> rights(Agent a,Map<String,Object> row) {
        var allowed=new TreeSet<>(a.actions());
        if (!a.mode().equals("managed") || !"managed".equals(row.get("mode"))) return Set.of();
        allowed.retainAll(Arrays.asList(row.get("actions").toString().split(",")));
        return allowed;
    }

    record Beat(String id,String generation,String mode,String service,String engine,long size,String version,Set<String> actions) {}
    @PostMapping("/agent/register")
    public Object register(@AuthenticationPrincipal Agent a,@RequestBody Beat b) {
        return atomic(()->{
            allow(!blocked(a.fingerprint()) && a.equals(access.read().find(a.id())));
            var previous=current(a);
            if (previous!=null && "ONLINE".equals(previous.get("state")) && now()-((Number)previous.get("last_seen")).longValue()<90)
                throw new ResponseStatusException(HttpStatus.CONFLICT);
            invalidate(a.id());
            String gen=newId();
            db.update("DELETE FROM instance_state WHERE id=?",a.id());
            db.update("INSERT INTO instance_state VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                a.id(),a.fingerprint(),gen,"monitor","ONLINE",now(),"UNKNOWN","unknown",-1,"","");
            update(a,b,gen);
            audit(a.id(),a.id(),"REGISTER","");
            return Map.of("id",a.id(),"generation",gen,"mode",a.mode());
        });
    }
    private void update(Agent a,Beat b,String gen) {
        allow(a.id().equals(b.id()) && Set.of("monitor","managed").contains(b.mode()) && ACTIONS.containsAll(b.actions())
            && Set.of("RUNNING","STOPPED","UNKNOWN").contains(b.service())
            && Set.of("sqlite","postgresql","unknown").contains(b.engine())
            && b.size()>=-1 && b.version().matches("[a-zA-Z0-9._-]{0,64}"));
        String mode=a.mode().equals("managed")?b.mode():"monitor";
        var actions=new TreeSet<>(a.actions());
        actions.retainAll(b.actions());
        db.update("UPDATE instance_state SET last_seen=?,mode=?,service=?,engine=?,size_bytes=?,version=?,actions=? WHERE id=? AND generation=?",
                now(),mode,b.service(),b.engine(),b.size(),b.version(),String.join(",",actions),a.id(),gen);
    }
    @PostMapping("/agent/heartbeat")
    public Object heartbeat(@AuthenticationPrincipal Agent a,@RequestBody Beat b) {
        return atomic(()->{
            var row=current(a);
            allow(row!=null && row.get("generation").equals(b.generation()) && !blocked(a.fingerprint())
                && "ONLINE".equals(row.get("state")));
            update(a,b,b.generation());
            return Map.of("mode",a.mode());
        });
    }
    record Session(String generation) {}
    @PostMapping("/agent/stop")
    public Object stop(@AuthenticationPrincipal Agent a,@RequestBody Session session) {
        return atomic(()->{
            active(a,session.generation());
            invalidate(a.id());
            db.update("UPDATE instance_state SET state='STOPPED' WHERE id=?",a.id());
            audit(a.id(),a.id(),"STOP","");
            return Map.of();
        });
    }
    private void invalidate(String id) {
        db.update("""
            UPDATE management_job SET status=CASE WHEN status='STARTED' THEN 'UNKNOWN' ELSE 'CANCELLED' END,updated=?
            WHERE instance_id=? AND status IN ('QUEUED','OFFERED','STARTED')
            """,now(),id);
    }
    @PostMapping("/agent/leave")
    public Object leave(@AuthenticationPrincipal Agent a,@RequestBody Session session) {
        return atomic(()->{
            var row=current(a);
            allow(row!=null && row.get("generation").equals(session.generation()));
            remove(a,a.id());
            return Map.of();
        });
    }
    private void remove(Agent a,String actor) {
        invalidate(a.id());
        db.update("INSERT INTO blocked_cert VALUES(?,?) ON CONFLICT DO NOTHING",a.fingerprint(),now());
        db.update("DELETE FROM instance_state WHERE id=?",a.id());
        audit(actor,a.id(),"REVOKE","");
    }
    record Revoke(String id,String generation) {}
    @PostMapping("/revoke")
    public Object revoke(@AuthenticationPrincipal User user,@RequestBody Revoke request) {
        return atomic(()->{
            allow(user.role().equals("admin") && user.sees(request.id()));
            Agent a=access.read().find(request.id());
            allow(a!=null && current(a)!=null && current(a).get("generation").equals(request.generation()));
            remove(a,user.name());
            return Map.of();
        });
    }

    @GetMapping("/overview")
    public Object overview(@AuthenticationPrincipal User user) {
        return atomic(()->{
            Policy p=access.read();
            var instances=new ArrayList<Map<String,Object>>();
            var jobs=new ArrayList<Map<String,Object>>();
            for (var row:db.queryForList("SELECT * FROM instance_state ORDER BY id")) {
                String id=(String)row.get("id");
                Agent a=p.find(id);
                if (!user.sees(id) || a==null || !a.fingerprint().equals(row.get("fingerprint")) || blocked(a.fingerprint())) continue;
                var view=new LinkedHashMap<>(row);
                view.remove("fingerprint");
                view.put("mode",a.mode().equals("monitor")?"monitor":row.get("mode"));
                view.put("host",a.host()); view.put("name",a.name());
                view.put("state",status(row));
                view.put("actions",user.writes(id) && status(row).equals("ONLINE")?rights(a,row):Set.of());
                instances.add(view);
                jobs.addAll(db.queryForList("""
                    SELECT id,instance_id,actor,action,status,created,updated,receipt FROM management_job
                    WHERE instance_id=? AND fingerprint=? ORDER BY updated DESC LIMIT 30
                    """,id,a.fingerprint()));
            }
            jobs.sort(Comparator.comparingLong(j->-((Number)j.get("updated")).longValue()));
            return Map.of("user",user.name(),"role",user.role(),"instances",instances,
                    "jobs",jobs.stream().limit(100).toList(),"time",now());
        });
    }
    record Batch(UUID requestId,String action,Map<String,String> targets) {}
    @PostMapping("/jobs")
    public Object submit(@AuthenticationPrincipal User user,@RequestBody Batch batch) {
        return atomic(()->{
            allow(batch.requestId()!=null && ACTIONS.contains(batch.action()) &&
                    !batch.targets().isEmpty() && batch.targets().size()<=100);
            Policy p=access.read();
            var result=new ArrayList<String>();
            for (var item:batch.targets().entrySet()) {
                Agent a=p.find(item.getKey());
                allow(a!=null && user.writes(a.id()) && rights(a,active(a,item.getValue())).contains(batch.action()));
                String id=batch.requestId()+"."+a.id();
                int added=db.update("""
                    INSERT INTO management_job VALUES(?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO NOTHING
                    """,id,a.id(),item.getValue(),a.fingerprint(),user.name(),batch.action(),"QUEUED",now(),now()+120,now(),"");
                if (added==1) audit(user.name(),a.id(),"QUEUE_"+batch.action(),id);
                else allow(db.queryForObject("SELECT count(*) FROM management_job WHERE id=? AND actor=? AND generation=? AND action=?",
                        Integer.class,id,user.name(),item.getValue(),batch.action())==1);
                result.add(id);
            }
            return result;
        });
    }

    @PostMapping("/agent/poll")
    public synchronized DeferredResult<Object> poll(@AuthenticationPrincipal Agent a,@RequestBody Session session) {
        active(a,session.generation());
        var reply=new DeferredResult<Object>(20000L,Map.of());
        var entry=new Pending(a,session.generation(),reply);
        var old=polls.put(a.id(),entry);
        if (old!=null) old.result.setResult(Map.of());
        reply.onCompletion(()->{ synchronized(this) { polls.remove(a.id(),entry); } });
        return reply;
    }
    private boolean approved(Agent a,Map<String,Object> row,Map<String,Object> job) {
        return rights(a,row).contains(job.get("action")) && access.read().users().stream()
            .anyMatch(u->u.name().equals(job.get("actor")) && u.writes(a.id()));
    }
    @Scheduled(fixedDelay=1000)
    public synchronized void dispatch() {
        db.update("""
            UPDATE management_job SET status=CASE WHEN status='STARTED' THEN 'UNKNOWN' ELSE 'EXPIRED' END,updated=?
            WHERE status IN ('QUEUED','OFFERED','STARTED') AND expires<=?
            """,now(),now());
        for (Pending pending:List.copyOf(polls.values())) {
            if (pending.result.isSetOrExpired()) continue;
            Agent a=pending.agent;
            try {
                var row=active(a,pending.generation);
                var jobs=db.queryForList("""
                    SELECT * FROM management_job WHERE instance_id=? AND generation=? AND status='QUEUED'
                    ORDER BY created,id LIMIT 1
                    """,a.id(),pending.generation);
                if (jobs.isEmpty()) continue;
                var job=jobs.getFirst();
                boolean ok=approved(a,row,job);
                db.update("UPDATE management_job SET status=?,updated=? WHERE id=?",ok?"OFFERED":"CANCELLED",now(),job.get("id"));
                if (ok) pending.result.setResult(Map.of("id",job.get("id"),"action",job.get("action"),
                    "generation",pending.generation,"expires",job.get("expires")));
            } catch (ResponseStatusException denied) { pending.result.setErrorResult(denied); }
        }
    }
    record Work(String generation,String id,String action,String outcome,String receipt) {}
    @PostMapping("/agent/start")
    public Object start(@AuthenticationPrincipal Agent a,@RequestBody Work work) {
        return atomic(()->{
            var row=active(a,work.generation());
            var jobs=db.queryForList("""
                SELECT * FROM management_job WHERE id=? AND instance_id=? AND generation=? AND action=?
                AND status='OFFERED' AND expires>?
                """,work.id(),a.id(),work.generation(),work.action(),now());
            allow(jobs.size()==1 && approved(a,row,jobs.getFirst()));
            db.update("UPDATE management_job SET status='STARTED',updated=?,expires=? WHERE id=?",now(),now()+3600,work.id());
            audit(a.id(),a.id(),"START",work.id());
            return Map.of("accepted",true);
        });
    }
    @PostMapping("/agent/receipt")
    public Object receipt(@AuthenticationPrincipal Agent a,@RequestBody Work w) {
        return atomic(()->{
            allow(!blocked(a.fingerprint()) && Set.of("OK","FAILED","UNKNOWN").contains(w.outcome())
                    && w.receipt().matches("[a-zA-Z0-9_.:-]{1,160}"));
            int n=db.update("""
                UPDATE management_job SET status=?,receipt=?,updated=? WHERE id=? AND instance_id=? AND generation=?
                AND fingerprint=? AND action=? AND status IN ('STARTED','UNKNOWN')
                """,w.outcome(),w.receipt(),now(),w.id(),a.id(),w.generation(),a.fingerprint(),w.action());
            if (n==1) audit(a.id(),a.id(),w.outcome(),w.id());
            else allow(db.queryForObject("""
                SELECT count(*) FROM management_job WHERE id=? AND fingerprint=? AND generation=? AND action=? AND status=? AND receipt=?
                """,Integer.class,w.id(),a.fingerprint(),w.generation(),w.action(),w.outcome(),w.receipt())==1);
            return Map.of("accepted",true);
        });
    }

    @GetMapping(value="/events",produces="text/event-stream")
    public SseEmitter events() {
        var listener=new SseEmitter(30000L);
        listeners.add(listener);
        listener.onCompletion(()->listeners.remove(listener));
        listener.onTimeout(()->listeners.remove(listener));
        return listener;
    }
    @Scheduled(fixedDelay=4000)
    public void notifyViews() {
        for (var listener:listeners) try { listener.send("refresh"); }
        catch (Exception disconnected) { listeners.remove(listener); }
    }
}
