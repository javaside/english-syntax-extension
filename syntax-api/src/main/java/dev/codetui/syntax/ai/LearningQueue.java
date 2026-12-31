package dev.codetui.syntax.ai;

import org.springframework.web.server.ResponseStatusException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import static org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE;

/** Orders Redis probes only. No servlet, JDBC, transport or Redis work under the monitor. */
final class LearningQueue {
    private static final long INTERVAL=Duration.ofMillis(250).toNanos();
    private final int capacity, perUser;
    private final long timeout;
    private final Lane interactive=new Lane(), standard=new Lane();
    private int size, burst;
    private final Map<Integer,Ticket> preparing=new HashMap<>();
    private Ticket probing;
    private long generation;

    LearningQueue(int capacity,int perUser,Duration timeout) {
        this.capacity=capacity;
        this.perUser=perUser;
        this.timeout=timeout.toNanos();
    }

    private static ResponseStatusException busy() {
        return new ResponseStatusException(SERVICE_UNAVAILABLE,"QUEUE_BUSY");
    }

    private final class Lane {
        final LinkedHashMap<UUID,List<Ticket>> users=new LinkedHashMap<>();
        int count(UUID user) { return users.getOrDefault(user,List.of()).size(); }
        Ticket ready(long now) {
            for(var tickets:users.values()) for(var ticket:tickets)
                if(now-ticket.readyAt>=0 && now-ticket.deadline<0 && !preparing.containsKey(ticket.model)) return ticket;
            return null;
        }
    }

    Ticket join(UUID user,boolean priority) { return join(user,priority,0); }

    synchronized int waitingCount() { return size; }
    synchronized boolean hasWaiters() { return size!=0; }

    synchronized Ticket join(UUID user,boolean priority,int model) {
        if(size>=capacity || interactive.count(user)+standard.count(user)>=perUser) throw busy();
        var ticket=new Ticket(user,priority?interactive:standard,model);
        ticket.lane.users.computeIfAbsent(user,k->new ArrayList<>()).add(ticket);
        size++;
        notifyAll();
        return ticket;
    }

    synchronized Ticket next() {
        if(probing!=null) return probing;
        long now=System.nanoTime();
        boolean preferFast=burst<3;
        var first=(preferFast?interactive:standard).ready(now);
        return first!=null?first:(preferFast?standard:interactive).ready(now);
    }

    // A local release can make any shared account/IP/site window available.
    synchronized void released() {
        generation++;
        long now=System.nanoTime();
        for(var lane:List.of(standard,interactive)) for(var tickets:lane.users.values())
            for(var ticket:tickets) ticket.readyAt=now;
        notifyAll();
    }

    final class Ticket implements AutoCloseable {
        final UUID user;
        final Lane lane;
        long readyAt=System.nanoTime(), observed;
        final long deadline=readyAt+timeout;
        boolean removed;

        final int model;
        Ticket(UUID user,Lane lane,int model) { this.user=user; this.lane=lane; this.model=model; }

        // Re-evaluate rotation and burst after concurrent preparations. Never wait with a plan.
        boolean tryProbe() {
            synchronized(LearningQueue.this) {
                check();
                preparing.remove(model,this);
                if(next()!=this) {
                    LearningQueue.this.notifyAll();
                    return false;
                }
                probing=this;
                observed=generation;
                return true;
            }
        }

        void defer() {
            synchronized(LearningQueue.this) { readyAt=System.nanoTime()+INTERVAL; }
        }

        void check() {
            if(Thread.currentThread().isInterrupted()) throw new CancellationException();
            if(System.nanoTime()-deadline>=0) throw busy();
        }

        void await(Runnable heartbeat) {
            long beat=System.nanoTime();
            while(true) {
                check();
                if(System.nanoTime()-beat>=0) {
                    heartbeat.run();
                    beat=System.nanoTime()+INTERVAL;
                }
                synchronized(LearningQueue.this) {
                    check();
                    if(next()==this) {
                        preparing.put(model,this);
                        LearningQueue.this.notifyAll();
                        return;
                    }
                    long now=System.nanoTime();
                    long delay=Math.min(deadline-now,beat-now);
                    if(readyAt-now>0) delay=Math.min(delay,readyAt-now);
                    try { TimeUnit.NANOSECONDS.timedWait(LearningQueue.this,delay); }
                    catch(InterruptedException closed) {
                        Thread.currentThread().interrupt();
                        throw new CancellationException();
                    }
                }
            }
        }

        void retry() {
            synchronized(LearningQueue.this) {
                if(observed==generation) readyAt=System.nanoTime()+INTERVAL;
                probing=null;
                LearningQueue.this.notifyAll();
            }
        }

        void granted() { remove(true); }
        public void close() { remove(false); }
        private void remove(boolean grant) {
            synchronized(LearningQueue.this) {
                if(removed) return;
                removed=true;
                preparing.remove(model,this);
                if(probing==this) probing=null;
                size--;
                var tickets=lane.users.get(user);
                tickets.remove(this);
                if(grant || tickets.isEmpty()) lane.users.remove(user);
                if(grant) {
                    if(!tickets.isEmpty()) lane.users.put(user,tickets);
                    burst=lane==interactive?Math.min(3,burst+1):0;
                }
                if(size==0) burst=0;
                LearningQueue.this.notifyAll();
            }
        }
    }
}
