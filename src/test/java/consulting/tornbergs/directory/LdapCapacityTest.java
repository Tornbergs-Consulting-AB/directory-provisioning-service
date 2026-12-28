// Copyright 2026 Tornbergs Consulting AB
// SPDX-License-Identifier: Apache-2.0
package consulting.tornbergs.directory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class LdapCapacityTest {
 private void waiting(LdapCapacity gate,int expected) throws Exception {
  long end=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
  while(gate.snapshot().waiting()!=expected && System.nanoTime()<end)Thread.sleep(2);
  assertEquals(expected,gate.snapshot().waiting());
 }
 @Test void defaultsPermitSixteenOperations() {
  var g=new LdapCapacity(16,16,1000);List<LdapCapacity.Lease> leases=new ArrayList<>();
  try {for(int i=0;i<16;i++)leases.add(g.acquire());assertEquals(16,g.snapshot().active());assertEquals(16,g.snapshot().admitted());}
  finally{leases.forEach(LdapCapacity.Lease::close);}
  assertEquals(0,g.snapshot().active());assertEquals(16,g.snapshot().completed());
 }
 @Test void queueIsBoundedAndFifoAndCanRecover() throws Exception {
  var g=new LdapCapacity(1,2,3000);var holder=g.acquire();
  try(var pool=Executors.newFixedThreadPool(2)) {
   Future<LdapCapacity.Lease> a=pool.submit(g::acquire);waiting(g,1);
   Future<LdapCapacity.Lease> b=pool.submit(g::acquire);waiting(g,2);
   assertEquals("WAITING_FULL",assertThrows(LdapCapacity.Busy.class,g::acquire).reason);assertEquals(1,g.snapshot().active());
   holder.close();var first=a.get(2,TimeUnit.SECONDS);assertFalse(b.isDone());first.close();
   b.get(2,TimeUnit.SECONDS).close();assertEquals(0,g.snapshot().active());assertEquals(0,g.snapshot().waiting());
   try(var again=g.acquire()){assertEquals(1,g.snapshot().active());}
   assertEquals(4,g.snapshot().completed());assertEquals(1,g.snapshot().full());
  }finally{holder.close();}
 }
 @Test void timedOutWaiterReleasesWaitingReservation() {
  var g=new LdapCapacity(1,1,25);
  try(var holder=g.acquire()) {
   assertTimeoutPreemptively(Duration.ofSeconds(2),()->assertEquals("WAIT_TIMEOUT",assertThrows(LdapCapacity.Busy.class,g::acquire).reason));
   assertEquals(0,g.snapshot().waiting());assertEquals(1,g.snapshot().active());assertEquals(1,g.snapshot().timedOut());
  }
  try(var recovered=g.acquire()){assertEquals(1,g.snapshot().active());}
 }
 @Test void interruptionPreservesFlagAndDoesNotLeakCapacity() throws Exception {
  var g=new LdapCapacity(1,1,3000);AtomicBoolean flag=new AtomicBoolean();AtomicReference<String> reason=new AtomicReference<>();
  try(var holder=g.acquire()) {
   Thread t=new Thread(()->{try(var ignored=g.acquire()){fail("Must not acquire");}catch(LdapCapacity.Busy e){reason.set(e.reason);flag.set(Thread.currentThread().isInterrupted());}});
   t.start();waiting(g,1);t.interrupt();t.join(2000);assertFalse(t.isAlive());
   assertEquals("INTERRUPTED",reason.get());assertTrue(flag.get());assertEquals(0,g.snapshot().waiting());assertEquals(1,g.snapshot().interrupted());
  }
  try(var recovered=g.acquire()){assertEquals(1,g.snapshot().active());}
 }
 @Test void zeroWaitingLimitRejectsOverflow() {
  var g=new LdapCapacity(1,0,1000);
  try(var holder=g.acquire()){assertEquals("WAITING_FULL",assertThrows(LdapCapacity.Busy.class,g::acquire).reason);assertEquals(0,g.snapshot().waiting());}
 }
 @Test void zeroTimeoutPreservesFailFastOption() {
  var g=new LdapCapacity(1,16,0);
  try(var holder=g.acquire()){assertEquals("WAIT_DISABLED",assertThrows(LdapCapacity.Busy.class,g::acquire).reason);assertEquals(0,g.snapshot().waiting());}
 }
 @Test void failedOperationAndDoubleCloseReleaseExactlyOnce() {
  var g=new LdapCapacity(1,0,0);var lease=g.acquire();
  try{throw new IllegalStateException("Synthetic operation failure");}catch(IllegalStateException expected){}finally{lease.close();lease.close();}
  try(var again=g.acquire()) {
   assertEquals(1,g.snapshot().active());assertThrows(LdapCapacity.Busy.class,g::acquire);
  }
  assertEquals(2,g.snapshot().completed());
 }
 @Test void rejectsInvalidLimits() {
  for(int[] c:new int[][]{{0,16,1000},{1025,16,1000},{16,-1,1000},{16,1025,1000},{16,16,-1},{16,16,30001}})
   assertThrows(IllegalArgumentException.class,()->new LdapCapacity(c[0],c[1],c[2]));
 }
 @Test void concurrentBurstNeverExceedsLimitsOrLeaksSlots() throws Exception {
  var g=new LdapCapacity(4,8,500);AtomicInteger working=new AtomicInteger(),peak=new AtomicInteger();
  try(var pool=Executors.newFixedThreadPool(32)) {
   List<Future<?>> tasks=new ArrayList<>();
   for(int i=0;i<128;i++)tasks.add(pool.submit(()->{
    try(var lease=g.acquire()) {
     int now=working.incrementAndGet();peak.accumulateAndGet(now,Math::max);
     try{Thread.sleep(5);}catch(InterruptedException e){Thread.currentThread().interrupt();}finally{working.decrementAndGet();}
    }catch(LdapCapacity.Busy expected){}
   }));
   for(var f:tasks)f.get(5,TimeUnit.SECONDS);
  }
  var s=g.snapshot();assertTrue(peak.get()<=4);assertEquals(0,s.active());assertEquals(0,s.waiting());
  assertEquals(s.admitted(),s.completed());assertEquals(128,s.admitted()+s.full()+s.timedOut()+s.interrupted());
 }
 @Test void onlyAdmissionRejectionAdvertisesRetryAfter() {
  var busy=new Api.Reply("1","iga-1",null,"FAILED","SERVICE_BUSY","Busy",null,null);
  assertEquals("1",ProvisioningResource.response(503,busy,"iga-1").getHeaderString("Retry-After"));
  var other=new Api.Reply("1","iga-1",null,"FAILED","DIRECTORY_UNAVAILABLE","Unavailable",null,null);
  assertNull(ProvisioningResource.response(503,other,"iga-1").getHeaderString("Retry-After"));
 }
 @Test void serviceReleasesAdmissionAfterConnectionSetupFailure() {
  var service=new LdapService();service.allowed="cn=svc,dc=example";
  service.maxConcurrent=1;service.maxWaiting=0;service.capacityWait=0;
  service.truststore=java.util.Optional.empty();service.trustPassword=java.util.Optional.empty();
  service.connectTimeout=5000;service.operationTimeout=5000;
  for(int i=0;i<3;i++) {
   var failure=assertThrows(Api.Failure.class,()->service.checkConnection("cn=svc,dc=example","synthetic","capacity-test"));
   assertEquals("TLS_NOT_CONFIGURED",failure.code); // Not SERVICE_BUSY on subsequent attempts.
  }
 }

}
