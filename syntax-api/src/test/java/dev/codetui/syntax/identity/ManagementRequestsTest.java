package dev.codetui.syntax.identity;

import jakarta.servlet.http.HttpSession;
import java.security.Principal;
import java.time.Clock;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletRequest;
import org.testcontainers.postgresql.PostgreSQLContainer;
import static org.junit.jupiter.api.Assertions.*;

class ManagementRequestsTest {
    private static final Principal ADMIN=()->"admin";
    private static LocalManagement service(JdbcTemplate db) {
        return service(db,Clock.systemUTC());
    }
    private static LocalManagement service(JdbcTemplate db,Clock clock) {
        var env=new MockEnvironment();
        env.setActiveProfiles("local");
        return new LocalManagement(env,Optional.of(clock),db,null,null) {
            @Override boolean authorized(HttpSession session,Principal principal) { return principal==ADMIN; }
            @Override boolean current(HttpSession session) { return true; }
        };
    }
    private static ManagementApi api(LocalManagement service) {
        return new ManagementApi(null,null,service,null,null,null,null,null,null);
    }
    private static MockHttpServletRequest get(String... headers) {
        var r=new MockHttpServletRequest("GET","/api/admin/v1/requests");
        r.setLocalAddr("127.0.0.1");
        r.setRemoteAddr("127.0.0.1");
        r.addHeader("Host","127.0.0.1:"+r.getLocalPort());
        for(int i=0;i<headers.length;i+=2) r.addHeader(headers[i],headers[i+1]);
        return r;
    }
    @Test void checksTrustAndGrantBeforeParsingStrictSingleValueHeaders() {
        var api=api(service(null));
        var bad=get("X-Search","%zz");
        assertEquals(403,api.requests(bad,()->"other").getStatusCode().value());
        bad.setQueryString("search=foo");
        assertEquals(403,api.requests(bad,ADMIN).getStatusCode().value());
        for(var word:List.of("%","%zz","%C3%28","%00","%0A","a+b","a,b","%20","a".repeat(161)))
            assertEquals(400,api.requests(get("X-Search",word),ADMIN).getStatusCode().value(),word);
        for(var hours:List.of("0","49","1.5","-1","1,2","9999999999999"))
            assertEquals(400,api.requests(get("X-Since",hours),ADMIN).getStatusCode().value());
        for(String name:List.of("X-Task","X-Status"))
            assertEquals(400,api.requests(get(name,"bogus"),ADMIN).getStatusCode().value());
        Map.of("X-Search","x","X-Task","CORE","X-Status","USED","X-Since","1").forEach((name,value)->
            assertEquals(400,api.requests(get(name,value,name,value),ADMIN).getStatusCode().value()));
    }
    private static LocalManagement.Page page(ManagementApi api,String... headers) {
        return assertInstanceOf(LocalManagement.Page.class,api.requests(get(headers),ADMIN).getBody());
    }
    @Test void finalAttemptDrivesFailuresBeforePagingAndUtcLearningStats() {
        try(var pg=new PostgreSQLContainer("postgres:17-alpine")) {
            pg.start();
            var data=new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
            org.flywaydb.core.Flyway.configure().dataSource(data).load().migrate();
            var db=new JdbcTemplate(data);
            db.update("insert into quota_policy values (1,1000,500,100,1,1000000,1000000,20,9,2)");
            db.update("insert into model_draft(version,model,price_version,master_id,nonce,ciphertext,operator) values (1,'deepseek-flash',1,?,?,?,'operator')",
                    new byte[32],new byte[12],new byte[16]);
            db.update("""
                insert into quota_request(id,account_id,device_id,idem_key,task,template_version,digest,policy_version,
                    reserved_day,created_at,micros,points,status,usage,client,trial_model,trial_valid)
                select (lpad(i::text,8,'0')||'-1111-1111-1111-111111111111')::uuid,
                    case when i>=5 then gen_random_uuid() else ? end,case when i<>5 then gen_random_uuid() end,
                    gen_random_uuid(),'CORE',1,?,1,day_at::date,day_at,100,10,state,debit,
                    case when i=5 then 'ADMIN' else 'CHROME' end,case when i=5 then 1 end,case when i=5 then false end
                from (values (0,'USED',7),(1,'RELEASED',0),(2,'RELEASED',0),(3,'CANCELLED',2),
                    (4,'FALLBACK',0),(5,'USED',0),(6,'DISPATCHED',0),(7,'USED',8)) t(i,state,debit)
                cross join lateral (select timestamptz '2026-01-02 05:00Z'-i*interval '1 hour' as day_at) d
                """,UUID.randomUUID(),new byte[32]);
            db.update("""
                insert into quota_attempt(id,request_id,ordinal,dispatched_at,dispatch_day,micros,outcome,reason)
                select gen_random_uuid(),id,n,created_at,reserved_day,90,result,why from quota_request
                join (values (0,1,'CAPABILITY_REJECTED','STREAM_REJECTED'),(0,2,'USED','SUCCESS'),
                    (1,1,'PLATFORM_ERROR','TIMEOUT'),(2,1,'NOT_SENT','NOT_SENT'),(3,1,'CANCELLED','CANCELLED'),
                    (4,1,'CAPABILITY_REJECTED','STREAM_REJECTED'),(5,1,'USED','SUCCESS'),(6,1,null,null),
                    (7,1,'private body',null)) t(i,n,result,why) on left(id::text,8)::int=i
                """);
            var service=service(db,Clock.fixed(java.time.Instant.parse("2026-01-02T06:00:00Z"),java.time.ZoneOffset.ofHours(-8)));
            var api=api(service);
            var first=page(api,"X-Status","FAILED","X-Limit","1");
            assertEquals("00000001",first.items().getFirst().number());
            var rest=page(api,"X-Status","FAILED","X-Cursor",first.next());
            assertEquals(List.of("00000005"),rest.items().stream().map(LocalManagement.Call::number).toList());
            var attempt=first.items().getFirst().attempts().getFirst();
            assertEquals("PLATFORM_ERROR",attempt.outcome().name());
            assertEquals("TIMEOUT",attempt.reason().name());
            assertNull(page(api).items().getLast().attempts().getFirst().outcome());
            assertFalse(page(api).toString().contains("private body"));
            var stats=service.stats();
            assertEquals(1,stats.users());
            assertEquals(5,stats.calls());
            assertEquals(1,stats.success());
            assertEquals(1,stats.failures());
            assertEquals("9",stats.points());
            assertEquals(2,stats.running());
            assertEquals(0,stats.waiting());
            assertEquals(List.of(new LocalManagement.Incident("00000001",java.time.Instant.parse("2026-01-02T04:00:00Z"),
                    "CORE","超时，请检查网络或缩短输入")),stats.recent());
        }
    }
    @Test void matchesOnlyVisibleFieldsBeforePagingAndUsesFrozenEvidence() {
        try(var pg=new PostgreSQLContainer("postgres:17-alpine")) {
            pg.start();
            var data=new DriverManagerDataSource(pg.getJdbcUrl(),pg.getUsername(),pg.getPassword());
            org.flywaydb.core.Flyway.configure().dataSource(data).load().migrate();
            var db=new JdbcTemplate(data);
            db.update("insert into quota_policy values (1,1000,500,100,1,1000000,1000000,20,9,2)");
            db.update("""
                insert into model_draft(version,model,price_version,master_id,nonce,ciphertext,operator,settings)
                values (1,'old-model',4000000001,?, ?, ?, 'operator', '{"provider":"云+AI","model":"old-model","baseUrl":"private"}')
                """,new byte[32],new byte[12],new byte[16]);
            var account=UUID.randomUUID();
            db.update("""
                insert into quota_request(id,account_id,device_id,idem_key,task,template_version,digest,policy_version,
                    reserved_day,created_at,micros,points,status,model_version,price_version,queue_ms,settled_at)
                select (lpad(i::text,8,'0')||'-1111-1111-1111-111111111111')::uuid,?,gen_random_uuid(),gen_random_uuid(),
                    case when i=1 then 'CHAT' else 'CORE' end,1,?,1,current_date,now()-i*interval '1 hour'-interval '5 minutes',100,1,
                    case when i=2 then 'RELEASED' else 'USED' end,case when i>0 then 1 end,
                    case when i>0 then 4000000001 end,case when i>0 then 0 end,now()-i*interval '1 hour'-interval '5 minutes'+interval '2 seconds'
                from unnest(array[0,1,2,3,4,49]) i
                """,account,new byte[32]);
            db.update("""
                insert into quota_attempt(id,request_id,ordinal,dispatched_at,dispatch_day,micros,charged)
                select gen_random_uuid(),id,n,created_at+case when id::text like '00000004%' then interval '3 seconds'
                    else n*interval '500 milliseconds' end,current_date,90,case when n=1 then 90 end
                from quota_request cross join generate_series(1,2) n where id::text like '0000000_'||'-%'
                """);
            var service=service(db);
            var api=api(service);
            var all=service.requests(20,null).items();
            assertEquals(5,all.size());
            assertNull(all.getFirst().model());
            assertNull(all.getFirst().provider());
            assertNull(all.getFirst().queueMs());
            assertNull(all.getLast().elapsedMs());
            var first=page(api,"X-Search","%E4%BA%91%2Bai","X-Task","CORE","X-Status","USED","X-Limit","1","X-Since","48");
            var row=first.items().getFirst();
            assertEquals("00000003",row.number());
            assertEquals("old-model",row.model());
            assertEquals("云+AI",row.provider());
            assertEquals(0L,row.queueMs());
            assertEquals(1500L,row.elapsedMs());
            assertEquals("UNKNOWN",row.attempts().getFirst().meter());
            assertEquals("HELD",row.attempts().getLast().meter());
            assertEquals("0.000090",row.attempts().getLast().yuan());
            assertEquals("00000004",page(api,"X-Search","OLD","X-Cursor",first.next()).items().getFirst().number());
            assertTrue(row.userRef().matches("[0-9a-f]{12}"));
            assertEquals(5,page(api,"X-Search",row.userRef()).items().size());
            assertEquals(1,page(api,"X-Search",row.number()).items().size());
            assertEquals(1,page(api,"X-Search","%23"+row.number()).items().size());
            db.update("""
                insert into model_draft(version,model,price_version,master_id,nonce,ciphertext,operator,settings)
                values (2,'safe-model',4000000002,?, ?, ?, 'operator', '{"provider":"测试 sk-example123"}')
                """,new byte[32],new byte[]{1,0,0,0,0,0,0,0,0,0,0,0},new byte[16]);
            db.update("""
                insert into quota_request(id,account_id,device_id,idem_key,task,template_version,digest,policy_version,
                    reserved_day,created_at,micros,points,status,model_version,price_version)
                values ('aaaaaaaa-1111-1111-1111-111111111111',?,gen_random_uuid(),gen_random_uuid(),'CORE',1,?,1,
                    current_date,now()-interval '2 hours',100,0,'USED',2,4000000002)
                """,account,new byte[32]);
            assertTrue(page(api,"X-Search","example123").items().isEmpty());
            assertNull(page(api,"X-Search","safe-model").items().getFirst().provider());
            assertEquals(1,page(api,"X-Since","1").items().size());
            for(var term:List.of("%25","_","private",account.toString(),"%27%20OR%201%3D1"))
                assertTrue(page(api,"X-Search",term).items().isEmpty());
        }
    }
}
