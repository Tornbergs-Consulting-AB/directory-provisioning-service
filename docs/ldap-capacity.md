# LDAP admission and burst handling — 1.4.1-SNAPSHOT

DPS bounds how many requests may open/use an LDAP connection at once. This protects the service and its configured DC when IG sends concurrent requests or LDAP calls slow down. It is not a Quarkus worker-thread setting, an AD limit, or a claim that 16 is the optimal capacity of every deployment.

## Defaults and deployment settings

```properties
dps.max-concurrent-requests=16
dps.max-waiting-requests=16
dps.capacity-wait-timeout-ms=1000
```

The active default was 8 through 1.4.0; it is now 16. Existing external file, environment or JVM overrides still win: an explicit value of 8 remains 8 after upgrading. Restart after configuration changes. Active capacity must be 1–1024, waiting capacity 0–1024 and wait timeout 0–30000 ms. Invalid capacity settings prevent normal production startup. These are configuration validation bounds, not recommended maximum operating sizes.

The setting is per DPS process and shared by provisioning operations and authenticated connection tests. Multiple DPS instances each have their own capacity; their total load on a DC adds up. Account creation retains its separate one-at-a-time guard; this update does not queue creations behind CREATION_BUSY.

## Admission behavior

1. HTTPS/request validation and the allowed bind-DN check run first.
2. If an active slot is available, the request proceeds immediately.
3. Otherwise, a caller may reserve one of the bounded waiting places. It waits up to the configured timeout for an active slot.
4. A full waiting area, disabled waiting, timeout or interruption produces HTTP 503 SERVICE_BUSY without connecting/binding to AD or executing that rejected operation. Once admitted, the normal LDAP path and error handling apply.
5. The active slot is released on success or any failure. A timed-out/interrupted caller releases its waiting place. Waiting uses a fair semaphore so established waiters have priority over new arrivals at the active-slot boundary.

This is an in-process wait, not a durable queue or asynchronous fulfillment. Waiting calls hold a worker thread and their current request context. No credentials are stored in a persistent queue. The limit bounds waiters inside LDAP admission; it does not bound HTTP requests buffered or scheduled by the web server before reaching this point. It also does not promise strict network arrival order.

Set max-waiting-requests=0 to reject excess work without waiting. Setting capacity-wait-timeout-ms=0 also restores immediate rejection. An existing explicit max-concurrent-requests=8 can be retained during a controlled comparison.

## Responses and caller timeout

A rejected admission returns the existing 503/SERVICE_BUSY JSON envelope and adds `Retry-After: 1` (seconds). This is advice, not a promise that capacity will be free or that IG automatically honors the header/retries. Check rejected items in IG and retry through the supported workflow when appropriate.

The admission wait occurs before LDAP connection/bind and operations; it is additional to their timeouts. Request durationMs includes admission wait. Set IG's HTTP read timeout with enough margin for the admission wait plus all connection, authentication and LDAP processing, network and scheduling delays. For this integration the example targets use 60 seconds. Scheduling or JVM pauses can extend observed elapsed admission time beyond the timeout. A one-second wait is not a hard end-to-end deadline, nor does a longer client timeout fix overload.

No LDAP writes are automatically replayed. A client timeout after admission may leave a write outcome unknown; the existing operation-specific retry rules still apply. The rejection response guarantees no LDAP operation for that rejected attempt, not for other attempts using the same change item ID.

## Diagnostics

Startup INFO prints activeLimit, waitingLimit and waitTimeoutMs. Each rejection emits a WARN `capacity=rejected` with reason WAITING_FULL, WAIT_DISABLED, WAIT_TIMEOUT or INTERRUPTED, elapsed admission wait, current capacity and lifetime counters. The normal resource SERVICE_BUSY/status lines remain, so count either capacity=rejected or the resource SERVICE_BUSY events, not both together.

Enable temporary application DEBUG for per-request `capacity=admitted` and `capacity=released` records:

```properties
quarkus.log.category."consulting.tornbergs.directory".level=DEBUG
```

Fields include active, waiting, activeLimit, waitingLimit, admittedTotal, completedTotal, fullTotal, timeoutTotal, interruptedTotal and admissionWaitTotalMs. Counters are process-local, reset on restart and include connection tests. completedTotal means the admitted slot was released, including failed LDAP operations; it is not the successful fulfillment count. Snapshot fields are sampled concurrently and are diagnostic estimates rather than a transactional set of counters. Admission wait totals cover admitted requests; rejected wait time is on the rejection log itself. No additional metrics endpoint or monitoring dependency is introduced. Routine diagnostics do not log credentials or payloads.

## Upgrade and validate

Stop DPS, back up the runtime/config/IG export, and replace the entire quarkus-app folder with the compiled distribution's dist/quarkus-app. Retain external configuration/certificates. Source builds require Java 21 and `mvn clean verify`; deploy the entire target/quarkus-app from that build, not the repository's older dist snapshot. Confirm health/startup version 1.4.1-SNAPSHOT and the effective capacity startup line. No IG transformation change is required for this capacity update.

Validate in the lab before changing a busy installation. Compare active/waiting counts, SERVICE_BUSY rate, throughput, successful duration percentiles and LDAP failures using comparable workloads. Short bursts should succeed if a slot frees during the wait. Longer overload should remain bounded and return 503. Check connection tests as well as provisioning, denied/invalid requests, and capacity recovery after failures.

The automated concurrency fixtures verify bounded active work, waiting overflow, FIFO order for established waiters, wait expiry, interruption, release after failures and burst recovery. They do not measure production AD capacity, JVM pauses or IG retry behavior. Increase concurrency in measured steps: higher capacity may worsen DC/host saturation. Investigate the previously observed long processing pauses separately.

## Development checkpoint

1.4.0 profile attribute behavior was validated in the user's AD/IG lab: additions/removals, unrelated value preservation, empty attributes, all/last-value removal, identical/already-present retries, single-value conflict rejection and collection/publication. No automatic IG profile fulfillment verification was demonstrated. Keep 1.4.0 as the rollback baseline for this capacity change.

Supervisor updates are next, not implemented in 1.4.1. Capture the full original IG input for assigning a supervisor to an empty field, replacing a supervisor and removing one. Resolve the employee and supervisors by AD GUID/DN; use conflict and retry protection. Unconditional attribute overwrite remains a future backlog item. Single-DC operation remains an accepted limitation.
