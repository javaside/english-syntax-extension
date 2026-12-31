package dev.codetui.syntax.quota;

import dev.codetui.syntax.ai.Job;
import dev.codetui.syntax.security.DeviceSessionService.Principal;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.*;
import org.springframework.web.server.ResponseStatusException;
import java.util.*;
import static org.springframework.http.HttpStatus.*;

@Service
public final class Admission {
    // One Redis time source; accept all six windows or none. Rate entries survive close.
    private static final DefaultRedisScript<Long> TAKE = new DefaultRedisScript<>("""
            local t = redis.call('TIME')
            local now = t[1]*1000 + math.floor(t[2]/1000)
            for i,k in ipairs(KEYS) do
              redis.call('ZREMRANGEBYSCORE',k,'-inf',now)
              if redis.call('ZCARD',k) >= tonumber(ARGV[i]) then return 0 end
            end
            for i,k in ipairs(KEYS) do
              local ttl = i<=3 and 60000 or 900000
              redis.call('ZADD',k,now+ttl,ARGV[#ARGV])
              redis.call('PEXPIRE',k,ttl)
            end
            return 1
            """,Long.class);
    private static final DefaultRedisScript<Long> RELEASE = new DefaultRedisScript<>("""
            for i,k in ipairs(KEYS) do redis.call('ZREM',k,ARGV[1]) end
            return 1
            """,Long.class);
    private final StringRedisTemplate redis;
    private final List<String> limits;

    static final java.time.Duration HARD_LIMIT = java.time.Duration.ofSeconds(840);
    private final long timeoutNanos;

    private org.springframework.jdbc.core.JdbcTemplate db;
    @org.springframework.beans.factory.annotation.Autowired
    Admission(StringRedisTemplate redis, @Value("${quota.limits:}") String limits, org.springframework.jdbc.core.JdbcTemplate db,
              org.springframework.core.env.Environment env,Optional<dev.codetui.syntax.ai.Provider> injected) {
        this(redis,env.matchesProfiles("local") && injected.isEmpty()?"":limits);
        this.db=db;
    }
    Admission(StringRedisTemplate redis,String limits) {
        this(redis,limits,HARD_LIMIT);
    }

    Admission(StringRedisTemplate redis, String limits, java.time.Duration timeout) {
        timeoutNanos = timeout.toNanos();
        if (timeoutNanos <= 0 || timeoutNanos > HARD_LIMIT.toNanos()) throw new IllegalArgumentException();
        this.redis = redis;
        this.limits = List.of(limits.split(",",-1));
    }

    public Lease check(Principal actor, Job job) { return checkProfile(actor,job,null); }
    public Lease checkProfile(Principal actor, Job job,dev.codetui.syntax.ai.ManagedProfiles.Profile profile) {
        return prepareCheck(actor,job,profile).get();
    }
    // Read JDBC policy before taking a queued probe turn. Use immediately or discard.
    public java.util.function.Supplier<Lease> prepareCheck(Principal actor, Job job,dev.codetui.syntax.ai.ManagedProfiles.Profile profile) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) throw paused();
        var source=attrs.getRequest().getRemoteAddr();
        var windows=current();
        return ()->acquire(actor.accountId(),job,source,profile,windows);
    }

    public static boolean valid(String value) {
        return value!=null && value.matches("[1-9][0-9]{0,8}(,[1-9][0-9]{0,8}){5}");
    }
    private List<String> current() {
        if(db==null) return limits;
        return db.query("select windows from quota_active join quota_limits using(version)",
                rs->rs.next()?List.of(rs.getString(1).split(",",-1)):limits);
    }
    public boolean configured() { return valid(String.join(",",current())); }

    public boolean reachable() {
        try {
            return "PONG".equals(redis.execute((org.springframework.data.redis.core.RedisCallback<String>) c -> c.ping()));
        } catch (RuntimeException unavailable) { return false; }
    }

    Lease check(Principal actor, Job job, String source) {
        return acquire(actor.accountId(),job,source);
    }
    public Lease acquire(UUID account,Job job,String source) { return acquire(account,job,source,null); }
    public Lease acquire(UUID account,Job job,String source,dev.codetui.syntax.ai.ManagedProfiles.Profile profile) {
        return acquire(account,job,source,profile,current());
    }
    private Lease acquire(UUID account,Job job,String source,dev.codetui.syntax.ai.ManagedProfiles.Profile profile,List<String> limits) {
        if (source == null || source.isBlank() || job == null || !valid(String.join(",",limits))) throw paused();
        var keys = new ArrayList<String>();
        for (String prefix : List.of("{ai}:rate:","{ai}:live:")) {
            keys.add(prefix+"account:"+account);
            keys.add(prefix+"ip:"+source);
            keys.add(prefix+"site");
        }
        String id = UUID.randomUUID().toString();
        var args = new ArrayList<>(limits);
        if(profile!=null) {
            keys.add("{ai}:live:profile:"+profile.id());
            args.add(Integer.toString(profile.settings().concurrency()));
        }
        args.add(id);
        long deadline = System.nanoTime() + timeoutNanos;
        Long accepted;
        try { accepted = redis.execute(TAKE,keys,args.toArray()); }
        catch (RuntimeException unavailable) { throw paused(); }
        if (Long.valueOf(0).equals(accepted)) throw new ResponseStatusException(TOO_MANY_REQUESTS,"RATE_LIMITED");
        if (!Long.valueOf(1).equals(accepted)) throw paused();
        var lease = new Lease(keys.subList(3,keys.size()),id,deadline);
        if (deadline - System.nanoTime() <= 0) {
            lease.close();
            throw paused();
        }
        return lease;
    }

    private static ResponseStatusException paused() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE,"ADMISSION_UNAVAILABLE");
    }

    public final class Lease implements AutoCloseable {
        private final List<String> keys;
        private final String id;
        private final long deadline;
        private final Thread timer;
        private Runnable cancel;
        private boolean closed;

        private Lease(List<String> keys, String id, long deadline) {
            this.keys = keys;
            this.id = id;
            this.deadline = deadline;
            cancel = Thread.currentThread()::interrupt;
            timer = Thread.startVirtualThread(() -> {
                try { java.util.concurrent.TimeUnit.NANOSECONDS.sleep(deadline - System.nanoTime()); }
                catch (InterruptedException stopped) { return; }
                synchronized (this) {
                    if (!closed) cancel.run();
                }
            });
        }

        /** Bind a nonblocking, sticky cancellation before starting each transport. Never resets the deadline. */
        public synchronized void guard(Runnable abort) {
            if (closed || deadline - System.nanoTime() <= 0) throw paused();
            cancel = Objects.requireNonNull(abort);
        }

        @Override public void close() {
            synchronized (this) {
                if (closed) return;
                closed = true;
                timer.interrupt();
            }
            try { redis.execute(RELEASE,keys,id); }
            catch (RuntimeException unavailable) {
                System.getLogger(Admission.class.getName()).log(System.Logger.Level.WARNING,"Lease release deferred to TTL");
            }
        }
    }
}
