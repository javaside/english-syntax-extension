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
              redis.call('ZADD',k,now+ttl,ARGV[7])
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

    Admission(StringRedisTemplate redis, @Value("${quota.limits:}") String limits) {
        this.redis = redis;
        this.limits = List.of(limits.split(",",-1));
    }

    public Lease check(Principal actor, Job job) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs)) throw paused();
        return check(actor,job,attrs.getRequest().getRemoteAddr());
    }

    Lease check(Principal actor, Job job, String source) {
        if (source == null || source.isBlank() || job == null || limits.size()!=6
                || limits.stream().anyMatch(v -> !v.matches("[1-9][0-9]{0,8}"))) throw paused();
        var keys = new ArrayList<String>();
        for (String prefix : List.of("{ai}:rate:","{ai}:live:")) {
            keys.add(prefix+"account:"+actor.accountId());
            keys.add(prefix+"ip:"+source);
            keys.add(prefix+"site");
        }
        String id = UUID.randomUUID().toString();
        var args = new ArrayList<>(limits);
        args.add(id);
        Long accepted;
        try { accepted = redis.execute(TAKE,keys,args.toArray()); }
        catch (RuntimeException unavailable) { throw paused(); }
        if (accepted == null) throw paused();
        if (accepted != 1) throw new ResponseStatusException(TOO_MANY_REQUESTS,"RATE_LIMITED");
        return new Lease(keys.subList(3,6),id);
    }

    private static ResponseStatusException paused() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE,"ADMISSION_UNAVAILABLE");
    }

    public final class Lease implements AutoCloseable {
        private final List<String> keys;
        private final String id;
        private Lease(List<String> keys, String id) { this.keys = keys; this.id = id; }
        @Override public void close() {
            try { redis.execute(RELEASE,keys,id); }
            catch (RuntimeException unavailable) {
                System.getLogger(Admission.class.getName()).log(System.Logger.Level.WARNING,"Lease release deferred to TTL");
            }
        }
    }
}
