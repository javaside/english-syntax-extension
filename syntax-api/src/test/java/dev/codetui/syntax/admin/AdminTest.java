package dev.codetui.syntax.admin;

import dev.codetui.syntax.integration.SharedQuotaTest;
import jakarta.servlet.http.Cookie;
import org.junit.jupiter.api.*;
import org.springframework.boot.SpringApplication;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.web.server.ResponseStatusException;
import javax.net.ssl.*;
import java.security.*;
import java.security.cert.X509Certificate;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class AdminTest extends SharedQuotaTest {
    static final String CERT="jakarta.servlet.request.X509Certificate";
    final String password=UUID.randomUUID().toString();
    X509Certificate[] chain;
    Cookie cookie;
    @Override protected void configure(SpringApplication boot) {
        try {
            var tm=TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            tm.init((KeyStore)null);
            // Mock servlet TLS attribute only; no outbound connection or private key.
            chain=new X509Certificate[]{((X509TrustManager)tm.getTrustManagers()[0]).getAcceptedIssuers()[0]};
            boot.setDefaultProperties(Map.of("admin.peer","127.0.0.1","admin.operator","ops",
                    "admin.password-hash",new BCryptPasswordEncoder().encode(password),
                    "admin.cert-sha256",HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(chain[0].getEncoded()))));
        } catch(GeneralSecurityException e) { throw new AssertionError(e); }
    }
    @BeforeEach void login() throws Exception {
        var r=mvc.perform(post("/admin/login").secure(true).requestAttr(CERT,chain).with(csrf()).param("password",password))
                .andExpect(status().isFound()).andReturn().getResponse();
        cookie=r.getCookie("__Host-admin");
        assertTrue(cookie.isHttpOnly() && cookie.getSecure());
    }
    MockHttpServletRequestBuilder admin(String path) {
        return post("/admin/"+path).secure(true).requestAttr(CERT,chain).cookie(cookie).with(csrf());
    }
    @Test void isolation() throws Exception {
        mvc.perform(post("/admin/login").secure(true).with(csrf()).param("password",password)).andExpect(status().isForbidden());
        mvc.perform(post("/admin/login").secure(true).requestAttr(CERT,chain).with(csrf()).param("password","bad")).andExpect(status().isForbidden());
        mvc.perform(post("/admin/pause").secure(true).requestAttr(CERT,chain).cookie(cookie)).andExpect(status().isForbidden());
        mvc.perform(get("/admin/usage").secure(true).requestAttr(CERT,chain).with(user("ops").roles("ADMIN"))).andExpect(status().isForbidden());
        mvc.perform(admin("pause").with(r->{r.setRemoteAddr("192.0.2.1");return r;})).andExpect(status().isForbidden());
        mvc.perform(get("/admin/login").secure(true).requestAttr(CERT,chain)).andExpect(status().isOk());
        mvc.perform(get("/admin/usage").secure(true).requestAttr(CERT,chain).cookie(cookie)).andExpect(status().isOk());
        mvc.perform(get("/admin/usage").secure(true).cookie(cookie)).andExpect(status().isForbidden());
        mvc.perform(admin("logout")).andExpect(status().isNoContent());
        mvc.perform(get("/admin/usage").secure(true).requestAttr(CERT,chain).cookie(cookie)).andExpect(status().isForbidden());
    }
    int learningTokenStatus() throws Exception {
        return mvc.perform(get("/admin/usage").header("Authorization","Bearer "+chrome)).andReturn().getResponse().getStatus();
    }
    int count(String table) { return db.queryForObject("select count(*) from "+table,Integer.class); }
    int claimsAfterPause() throws Exception {
        UUID id=reserve();
        var tx=app.getBean(org.springframework.transaction.support.TransactionTemplate.class);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
            var claim=tx.execute(s->{
                try { mvc.perform(admin("pause").param("level","ALL").param("body","secret-body")).andExpect(status().isNoContent()); }
                catch(Exception e) { throw new AssertionError(e); }
                var f=pool.submit(()->assertThrows(ResponseStatusException.class,()->ledger.claim(id)).getStatusCode().value());
                long deadline=System.nanoTime()+TimeUnit.SECONDS.toNanos(5);
                while(!db.queryForObject("select exists(select from pg_stat_activity where pg_backend_pid()=any(pg_blocking_pids(pid)))",Boolean.class))
                    assertTrue(System.nanoTime()<deadline);
                return f;
            });
            assertEquals(503,claim.get());
        } finally { db.update("update quota_active set emergency=false,paused=false,preload_paused=false"); }
        return count("quota_attempt where request_id='"+id+"'");
    }
    boolean auditContainsBody() {
        String audit=db.queryForObject("select row_to_json(a)::text from admin_audit a where action='ALL'",String.class);
        assertTrue(audit.contains("ops"));
        return audit.contains("secret-body") || audit.contains(password) || audit.contains(chrome);
    }
    @Test void pauseBeforeClaim() throws Exception {
        assertEquals(403, learningTokenStatus()); assertEquals(0, claimsAfterPause()); assertFalse(auditContainsBody());
    }
    @Test void changesAndAuditAreAtomic() throws Exception {
        var id=devices.require(chrome,"learning").deviceId();
        db.update("alter table admin_audit add constraint fail check(false) not valid");
        try { assertThrows(jakarta.servlet.ServletException.class,()->mvc.perform(admin("devices/"+id+"/revoke"))); }
        finally { db.update("alter table admin_audit drop constraint fail"); }
        assertEquals(id,devices.require(chrome,"learning").deviceId());
        mvc.perform(admin("devices/"+id+"/revoke")).andExpect(status().isNoContent());
        assertThrows(ResponseStatusException.class,()->devices.require(chrome,"learning"));
        mvc.perform(admin("accounts/"+account+"/disable")).andExpect(status().isNoContent());
        assertThrows(ResponseStatusException.class,()->devices.require(idea,"learning"));
    }
    @Test void stalePolicy() throws Exception {
        db.update("insert into quota_policy values (2,1000,500,100,1,1000000,1000000,20,9,2)");
        try {
            mvc.perform(admin("policies").param("expected","1").param("version","2")).andExpect(status().isNoContent());
            mvc.perform(admin("policies").param("expected","1").param("version","1")).andExpect(status().isConflict());
            assertEquals(2,ledger.quota(devices.require(idea,"learning")).policyVersion());
        } finally { db.update("update quota_active set version=1"); }
    }
    @Test void policyCutAlertsOnEscalationOnly() {
        app.getBean(org.springframework.transaction.support.TransactionTemplate.class).executeWithoutResult(tx->{
            tx.setRollbackOnly();
            reserve();
            db.update("update quota_bucket set used=400,reserved=320 where kind='SITE'");
            int version=1;
            for(int cap:new int[]{900,850,800,720,900,1000}) {
                int next=version+10;
                db.update("insert into quota_policy values (?,?,500,100,1,1000000,1000000,20,9,2)",next,cap);
                int warn=count("security_event where event='WARN'");
                int preload=count("security_event where event='PRELOAD'");
                int all=count("security_event where event='ALL'");
                try {
                    mvc.perform(admin("policies").param("expected",""+version).param("version",""+next)).andExpect(status().isNoContent());
                } catch(Exception e) { throw new AssertionError(e); }
                assertEquals(warn+(version==1?1:0),count("security_event where event='WARN'"));
                assertEquals(preload+(cap==800?1:0),count("security_event where event='PRELOAD'"));
                assertEquals(all+(cap==720?1:0),count("security_event where event='ALL'"));
                version=next;
            }
        });
    }
    @Test void thresholds() throws Exception {
        var core=reserve();
        var vectors=json.readTree(java.nio.file.Files.readString(java.nio.file.Path.of("../shared-fixtures/official-ai-v1.json"))).get("vectors");
        var detail=java.util.stream.StreamSupport.stream(vectors.spliterator(),false)
                .filter(v->v.get("name").asString().equals("detail")).findFirst().orElseThrow().get("request");
        var task=dev.codetui.syntax.ai.Job.parse(dev.codetui.syntax.ai.Job.Client.CHROME,"detail",detail.toString());
        var actor=devices.require(chrome,"learning");
        var held=ledger.reserve(actor,UUID.randomUUID(),task);
        try {
            for(int i:new int[]{800,900,1000}) {
                db.update("update quota_bucket set reserved=? where kind='SITE'",i);
                String body=mvc.perform(get("/admin/usage").secure(true).requestAttr(CERT,chain).cookie(cookie))
                        .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
                assertTrue(body.contains(i==800?"WARN":i==900?"PRELOAD":"ALL"));
                assertFalse(body.contains(account.toString()));
                if(i==800) assertTrue(count("security_event where event='WARN'")>0);
                if(i==900) {
                    assertThrows(ResponseStatusException.class,()->ledger.reserve(actor,UUID.randomUUID(),task));
                    // Other commitments alone must reach PRELOAD, excluding this hold.
                    db.update("update quota_bucket set reserved=900+(select micros from quota_request where id=?) where kind='SITE'",held);
                    assertEquals("SITE_BUDGET",assertThrows(ResponseStatusException.class,()->ledger.claim(held)).getReason());
                    assertNotNull(reserve());
                }
                if(i==1000) {
                    assertThrows(ResponseStatusException.class,this::reserve);
                    db.update("update quota_bucket set reserved=1001 where kind='SITE'");
                    assertThrows(ResponseStatusException.class,()->ledger.claim(core));
                }
            }
        } finally { db.update("update quota_bucket set reserved=(select sum(reserved_delta) from quota_entry where kind='SITE') where kind='SITE'"); }
    }
    @Test void retentionWindows() {
        UUID id=reserve(), attempt=ledger.claim(id);
        app.getBean(dev.codetui.syntax.quota.Settlement.class).finish(attempt,
                new dev.codetui.syntax.quota.Settlement.Outcome(dev.codetui.syntax.quota.Settlement.Kind.NOT_SENT,null,false));
        db.update("insert into login_limits values ('old',current_date-2,1)");
        db.update("insert into security_event(event,created_at) values ('DENIED',now()-interval '31 days')");
        var retention=app.getBean(Retention.class);
        retention.purge(Instant.now());
        assertEquals(0,count("login_limits where bucket='old'"));
        assertEquals(0,count("security_event where event='DENIED' and created_at<now()-interval '30 days'"));
        assertEquals(1,count("quota_request where id='"+id+"'"));
        db.update("update quota_request set settled_at=now()-interval '49 hours' where id=?",id);
        retention.purge(Instant.now());
        assertEquals(0,count("quota_request where id='"+id+"'"));
        assertEquals(0,count("quota_attempt where id='"+attempt+"'"));
        assertTrue(count("usage_archive")>0);
        db.update("insert into admin_audit(operator,action,created_at) values ('old','ALL',now()-interval '91 days')");
        retention.purge(Instant.now());
        assertEquals(0,count("admin_audit where operator='old'"));
    }
    @Test void restoreAndPurge() {
        var retention=app.getBean(Retention.class);
        db.update("insert into identities select 'email','test@example.invalid',id from accounts where public_id=?",account);
        db.update("insert into login_limits values ('send:email:test@example.invalid',current_date,1)");
        devices.delete(account);
        assertEquals(0,count("login_limits where bucket like '%test@example.invalid'"));
        assertEquals(0,count("devices where account_id='"+account+"'"));
        var marker=db.queryForObject("select deleted_at from deletion_marker where account_id=?",java.sql.Timestamp.class,account).toInstant();
        db.update("delete from deletion_marker");
        db.update("insert into accounts(public_id) values (?) on conflict do nothing",account);
        db.update("insert into identities select 'email','test@example.invalid',id from accounts where public_id=?",account);
        db.update("insert into deletion_marker values (?,?)",account,java.sql.Timestamp.from(marker));
        retention.purge(Instant.now());
        assertFalse(devices.active(account));
        retention.replay(account,marker);
        assertEquals(0,count("identities"));
        assertFalse(devices.active(account));
        assertEquals(1,count("deletion_marker"));
        db.update("update deletion_marker set deleted_at=now()-interval '31 days'");
        retention.purge(Instant.now());
        assertEquals(0,count("deletion_marker"));
    }
}
