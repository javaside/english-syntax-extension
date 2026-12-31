package dev.codetui.syntax.ai;

import com.fasterxml.jackson.annotation.JsonInclude;
import dev.codetui.syntax.quota.*;
import dev.codetui.syntax.quota.Settlement.*;
import dev.codetui.syntax.security.DeviceSessionService.Principal;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;
import static org.springframework.http.HttpStatus.*;

@Service
public final class Gateway {
    public record Event(UUID requestId,int seq,String type,Object data) {}
    record Delta(String content) {}
    record Failure(String code,Instant retryAt,boolean dispatched,
                   @JsonInclude(JsonInclude.Include.NON_NULL) UUID requestId,
                   @JsonInclude(JsonInclude.Include.NON_NULL) String billing) {
        Failure(String code,Instant retryAt,boolean dispatched) { this(code,retryAt,dispatched,null,null); }
    }
    private Failure dispatchedFailure(UUID id,String code) {
        return provider.released(id) ? new Failure(code,null,true,id,"RELEASED") : new Failure(code,null,true);
    }
    interface Connection extends Consumer<Event> {
        void heartbeat();
        void reject(int status,Event error);
    }
    private final Admission admission;
    private final Ledger ledger;
    private final RepairChain chain;
    private final Settlement settlement;
    private final OfficialService provider;
    private final TemplateCatalog catalog = new TemplateCatalog();

    Gateway(Admission admission,Ledger ledger,RepairChain chain,Settlement settlement,OfficialService provider) {
        this.admission = admission;
        this.ledger = ledger;
        this.chain = chain;
        this.settlement = settlement;
        this.provider = provider;
    }

    private final LearningQueue queue=new LearningQueue(128,16,java.time.Duration.ofSeconds(75));

    public int waitingCount() { return queue.waitingCount(); }

    private static boolean interactive(Job job) {
        return switch(job.task()) {
            case DETAIL,CHAT,CORRECTION -> true;
            case REPAIR -> job.payload() instanceof Job.CorrectionRepair;
            default -> false;
        };
    }

    public void execute(Principal actor,UUID key,Job job,Consumer<Event> sink) {
        var waiting=start(actor,key,job,sink);
        if(waiting!=null) waiting.run();
    }

    Runnable start(Principal actor,UUID key,Job job,Consumer<Event> sink) {
        var wait=tryOnce(actor,key,job,sink,null,0L);
        if(wait==null) return null;
        // Capture no upstream credentials; reopen and repeat preflight on each turn.
        return ()->{
            try(var ticket=queue.join(actor.accountId(),interactive(job),wait.model())) {
                if(wait.deferred()) ticket.defer();
                do { ticket.await(()->probe(sink)); }
                while(tryOnce(actor,key,job,sink,ticket,wait.startedNanos())!=null);
            }
        };
    }

    private static void probe(Consumer<Event> sink) {
        if(sink instanceof Connection c) c.heartbeat();
    }

    private record Wait(int model,boolean deferred,long startedNanos) {
        Wait(int model,boolean deferred) { this(model,deferred,System.nanoTime()); }
    }

    private Wait tryOnce(Principal actor,UUID key,Job job,Consumer<Event> sink,LearningQueue.Ticket ticket,long startedNanos) {
        ledger.checkSubmission(actor,key,job);
        try(var upstream=provider.upstream(job)) {
            var prompt=catalog.render(job);
            var plan=upstream.provider().prepare(job.task(),prompt);
            if(plan==null || plan.bounds()==null || plan.attempt()==null)
                throw new ResponseStatusException(SERVICE_UNAVAILABLE,"AI_PAUSED");
            ledger.preflight(actor,job,plan.bounds(),prompt);
            var acquire=admission.prepareCheck(actor,job,upstream.profile());
            int model=upstream.profile()==null?0:upstream.profile().id();
            if(ticket==null) {
                if(queue.hasWaiters()) return new Wait(model,false);
            } else {
                probe(sink);
                if(!ticket.tryProbe()) return new Wait(model,false);
            }
            Admission.Lease lease;
            try { lease=acquire.get(); }
            catch(ResponseStatusException denied) {
                if(denied.getStatusCode().value()!=429 || !"RATE_LIMITED".equals(denied.getReason())) throw denied;
                if(ticket!=null) ticket.retry();
                return new Wait(model,true);
            }
            try(lease) {
                long queueMs=0L;
                if(ticket!=null) {
                    queueMs=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-startedNanos);
                    ticket.granted();
                    probe(sink);
                    ticket.check();
                }
                dispatch(actor,key,job,sink,lease,plan,queueMs);
                return null;
            } finally { queue.released(); }
        }
    }

    private void dispatch(Principal actor,UUID key,Job job,Consumer<Event> sink,Admission.Lease lease,Provider.Plan plan,long queueMs) {
            UUID id = ledger.reserve(actor,key,job,plan.bounds(),queueMs,r->chain.reserve(actor,job,r));
            var call = new Call(id,sink);
            UUID attempt = ledger.claim(id);
            boolean success = false;
            ResponseStatusException refusal = null;
            try {
                var outcome = call.run(lease,plan.attempt(),false);
                settlement.finish(attempt,outcome);
                if(outcome.kind()==Kind.CAPABILITY_REJECTED) {
                    try { attempt = ledger.claimFallback(id); }
                    catch(ResponseStatusException denied) { refusal = denied; }
                    if(refusal==null) {
                        call = new Call(id,sink);
                        outcome = call.run(lease,plan.attempt(),true);
                        settlement.finish(attempt,outcome);
                    }
                }
                if(outcome.kind()==Kind.USED) {
                    chain.returned(id,call.text.toString());
                    success = true;
                }
            } catch(RuntimeException unavailable) {
                // A lost commit acknowledgement is not a reason to send again. Recovery owns stale holds.
                System.getLogger(Gateway.class.getName()).log(System.Logger.Level.WARNING,"Gateway settlement uncertain: {0}",id);
            }
            if(!call.disconnected) {
                if(refusal!=null) {
                    // The first attempt was dispatched, even though the second was refused.
                    var error = new Event(id,call.seq,"error",dispatchedFailure(id,refusal.getReason()));
                    if(sink instanceof Connection c) c.reject(refusal.getStatusCode().value(),error);
                    else sink.accept(error);
                } else if(success) call.send("done",Map.of());
                else call.send("error",dispatchedFailure(id,"UPSTREAM_ERROR"));
            }
    }

    // Keep servlet writes and settlement on the request thread. Only the isolated transport
    // thread is interrupted; never carry a cancellation into JDBC or Redis cleanup.
    static final class Call {
        final UUID id;
        final Consumer<Event> sink;
        final StringBuilder text = new StringBuilder();
        final BlockingQueue<String> chunks = new ArrayBlockingQueue<>(16);
        final CountDownLatch ended = new CountDownLatch(1);
        volatile boolean timedOut, stopped;
        boolean disconnected;
        int seq;
        Outcome transportResult;

        Call(UUID id,Consumer<Event> sink) { this.id=id; this.sink=sink; }
        void send(String type,Object data) { sink.accept(new Event(id,seq++,type,data)); }

        Outcome run(Admission.Lease lease,Provider.Attempt upstream,boolean fallback) {
            Thread worker = Thread.ofVirtual().unstarted(()->{
                try {
                    if(!timedOut && !Thread.currentThread().isInterrupted())
                        transportResult = upstream.invoke(fallback,this::enqueue);
                } catch(RuntimeException ignored) {
                    // Neither provider exceptions nor their messages cross the boundary.
                } finally { ended.countDown(); }
            });
            try {
                lease.guard(()->{
                    timedOut=true;
                    chunks.offer(""); // Wake an idle reader; a full queue already guarantees progress.
                    worker.interrupt();
                });
                worker.start();
            } catch(RuntimeException stopped) {
                Thread.interrupted();
                return new Outcome(Kind.NOT_SENT,null,false);
            }
            boolean overflow = false;
            try {
                long interval = TimeUnit.MILLISECONDS.toNanos(250);
                long nextProbe = System.nanoTime()+interval;
                while(!timedOut && (ended.getCount()!=0 || !chunks.isEmpty())) {
                    String delta = chunks.poll(nextProbe-System.nanoTime(),TimeUnit.NANOSECONDS);
                    if(timedOut) break;
                    if(System.nanoTime()-nextProbe>=0) {
                        if(ended.getCount()!=0 && sink instanceof Connection c) c.heartbeat();
                        nextProbe = System.nanoTime()+interval;
                    }
                    if(delta!=null) {
                        if(delta.length()>131072-text.length() || !java.nio.charset.StandardCharsets.UTF_8.newEncoder().canEncode(delta)) {
                            overflow=true;
                            break;
                        }
                        text.append(delta);
                        send("delta",new Delta(delta));
                    }
                }
            } catch(InterruptedException | RuntimeException closed) {
                disconnected=true;
            } finally {
                stopped=true;
                if(ended.getCount()!=0) worker.interrupt();
            }
            // Only cooperative cancellation gets a short window to report actual usage.
            // Snapshot once; a detached transport never owns settlement or the response.
            Outcome result = null;
            try {
                if(!timedOut && ended.await(250,TimeUnit.MILLISECONDS)) result = transportResult;
            } catch(InterruptedException closed) { disconnected=true; }
            Usage usage = result==null?null:result.usage();
            boolean emitted = !text.isEmpty() || result!=null && result.emitted();
            if(timedOut || overflow) return new Outcome(Kind.PLATFORM_ERROR,usage,emitted,
                    timedOut ? Reason.TIMEOUT : Reason.OVERFLOW);
            if(disconnected) return new Outcome(Kind.CANCELLED,usage,emitted);
            if(result==null) return new Outcome(Kind.UNKNOWN,null,emitted);
            if(result.kind()==Kind.CAPABILITY_REJECTED && (fallback || emitted || usage!=null && usage.output()!=0)
                    || result.kind()==Kind.USED && text.isEmpty()
                    || result.kind()==Kind.NOT_SENT && emitted) return new Outcome(Kind.PLATFORM_ERROR,usage,emitted);
            return new Outcome(result.kind(),usage,emitted,result.reason());
        }

        void enqueue(String delta) {
            if(stopped || timedOut || delta.isEmpty()) return;
            try { chunks.put(delta); }
            catch(InterruptedException closed) { throw new CancellationException(); }
        }
    }
}
