// Copyright 2026 Tornbergs Consulting AB
// SPDX-License-Identifier: Apache-2.0
package consulting.tornbergs.directory;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/** Per-instance bounded admission, before opening/binding an LDAP connection. */
final class LdapCapacity {
    record Snapshot(int active,int waiting,int limit,int waitingLimit,long admitted,long full,long timedOut,long interrupted,long completed,long totalWaitMs) {}
    static final class Busy extends RuntimeException {
        final String reason;
        Busy(String reason){super("LDAP admission: "+reason);this.reason=reason;}
    }
    final class Lease implements AutoCloseable {
        private final AtomicBoolean closed=new AtomicBoolean();
        final long waitMs;
        private Lease(long waitMs){this.waitMs=waitMs;}
        public void close(){if(closed.compareAndSet(false,true)){completed.increment();active.release();}}
    }
    private final Semaphore active,waiting;
    private final int limit,waitingLimit,waitMs;
    private final LongAdder admitted=new LongAdder(),full=new LongAdder(),timedOut=new LongAdder(),interrupted=new LongAdder(),completed=new LongAdder(),totalWaitMs=new LongAdder();
    static void validate(int limit,int waitingLimit,int waitMs) {
        if(limit<1 || limit>1024 || waitingLimit<0 || waitingLimit>1024 || waitMs<0 || waitMs>30000)
            throw new IllegalArgumentException("LDAP capacity requires active 1-1024, waiting 0-1024, wait 0-30000 ms");
    }
    LdapCapacity(int limit,int waitingLimit,int waitMs) {
        validate(limit,waitingLimit,waitMs);
        this.limit=limit;this.waitingLimit=waitingLimit;this.waitMs=waitMs;
        active=new Semaphore(limit,true);waiting=new Semaphore(waitingLimit);
    }
    Lease acquire() {
        long start=System.nanoTime();boolean reserved=false;
        try {
            // Timed zero wait respects the fair semaphore's existing waiters.
            if(active.tryAcquire(0,TimeUnit.MILLISECONDS))return admitted(start);
            if(waitMs==0 || !waiting.tryAcquire()) {
                full.increment();throw new Busy(waitMs==0?"WAIT_DISABLED":"WAITING_FULL");
            }
            reserved=true;
            if(!active.tryAcquire(waitMs,TimeUnit.MILLISECONDS)) {timedOut.increment();throw new Busy("WAIT_TIMEOUT");}
            return admitted(start);
        } catch(InterruptedException e) {
            interrupted.increment();Thread.currentThread().interrupt();throw new Busy("INTERRUPTED");
        } finally {if(reserved)waiting.release();}
    }
    private Lease admitted(long start) {
        long elapsed=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
        admitted.increment();totalWaitMs.add(elapsed);return new Lease(elapsed);
    }
    Snapshot snapshot(){return new Snapshot(limit-active.availablePermits(),waitingLimit-waiting.availablePermits(),limit,waitingLimit,admitted.sum(),full.sum(),timedOut.sum(),interrupted.sum(),completed.sum(),totalWaitMs.sum());}
}
