# `fortress4j-redis` — how the implementation pipeline works

A walk through the module, the `fortress4j-core` contracts it implements, and the Lua resources: the full chain from `tryAcquire()` down to the byte Redis returns.

---

## 1. Where this module sits

`fortress4j-redis` is one backend in a multi-module Maven reactor:

```
fortress4j-parent (pom)
├── fortress4j-core                  contracts + in-memory algorithms
├── fortress4j-redis        ← this    Redis-backed algorithms (Lettuce + Lua)
├── fortress4j-spring-boot-starter    @RateLimit + properties (not wired yet)
├── fortress4j-testkit                (empty scaffolding)
└── fortress4j-examples
```

The module itself is small:

| File | Role |
|---|---|
| `pom.xml` | depends on `fortress4j-core`, `lettuce-core`; Testcontainers + JUnit 5 for tests; jar gets `Automatic-Module-Name` |
| `redis/LuaScript.java` | script loader + EVALSHA cache + NOSCRIPT recovery |
| `redis/RedisFixedWindowRateLimiter.java` | adapter: config → ARGV, Redis reply → `RateLimitResult` |
| `redis/RedisSlidingWindowRateLimiter.java` | same, sliding-window semantics |
| `redis/RedisTokenBucketRateLimiter.java` | same, token-bucket semantics |
| `resources/lua/fixed_window.lua` | the actual atomic algorithm |
| `resources/lua/sliding_window.lua` | the actual atomic algorithm |
| `resources/lua/token_bucket.lua` | the actual atomic algorithm |
| `Main.java` | leftover `Hello` scaffolding, not part of the library |

The only contract it must satisfy is tiny (`fortress4j-core`):

```java
public interface RateLimiter<K> {
    RateLimitResult tryAcquire(K key);
}

public record RateLimitResult(boolean allowed, long remainingRequests,
                              long retryAfter, Instant resetAt) {}
```

Everything else — key mapping, clock, Redis connection — is local to the implementation.

---

## 2. The five-layer pipeline

```
 user code
   │  tryAcquire(key)
   ▼
RedisXxxRateLimiter          ← Java adapter: validate, map key, build ARGV, parse reply
   │  SCRIPT.run(commands, keys, args)
   ▼
LuaScript                    ← resource loader + SHA1 cache + EVALSHA + NOSCRIPT retry
   │  EVALSHA <sha> 1 <key> <arg1..arg4>
   ▼
Lettuce RedisCommands        ← multiplexed sync protocol on a StatefulRedisConnection
   │  RESP
   ▼
Redis server                 ← executes the whole script atomically, single-threaded
   │  { allowed, remaining, retryAfterMs, resetAfterMs }
   ▼
 back up: List<Object> → RateLimitResult
```

The important architectural decision: **all state mutation and decision-making lives in Lua, not Java.** Java never does `GET` → compute → `SET`. That would be a race across threads and across application instances. Redis executes a script as one uninterruptible unit, so the read-modify-write is atomic by construction.

---

## 3. Step-by-step for one call (`RedisFixedWindowRateLimiter`)

```java
public RateLimitResult tryAcquire(K key) {
    String redisKey = keyPrefix + keyMapper.apply(key);   // 1
    Instant now = clock.instant();                        // 2
    List<Object> r = SCRIPT.run(commands,                 // 3
            new String[]{redisKey},
            new String[]{limitArg, windowMsArg, windowMsArg,
                         String.valueOf(serverTimeOverrideMillis.getAsLong())});
    // 4
    boolean allowed      = ((Long) r.get(0)) == 1L;
    long remaining       = (Long) r.get(1);
    long retryAfterMs    = (Long) r.get(2);
    long resetAfterMs    = (Long) r.get(3);
    return new RateLimitResult(allowed, remaining, retryAfterMs,
                               resetAt(now, resetAfterMs));   // 5
}
```

1. **Key namespacing.** `keyPrefix + keyMapper.apply(key)`. Defaults: `"fortress4j:fw:"` + `String::valueOf`, so `tryAcquire("user:42")` → `fortress4j:fw:user:42`. The generic `K` and the mapper let you key on a user id, IP object, tenant, etc. without the library knowing your domain type.
2. **Client-side "now"** is captured *only* to convert the server's relative `resetAfterMs` into an absolute `Instant`. It is not used for the limiting decision.
3. **One round trip** (after warm-up) carrying everything the script needs: limit, window, TTL, time override.
4. **Reply parsing.** `ScriptOutputType.MULTI` → `List<Object>`; Redis integer replies arrive as `Long`. Positional contract, documented in the Lua header.
5. **`resetAt` is computed defensively** — `now.plusMillis(millis)` can overflow near `Instant.MAX`, so an exception degrades to `Instant.MAX` instead of propagating.

Constructor validation is the "fail fast" gate, before any Redis traffic:

- limit > 0, window > 0 (also enforced by the config records in core);
- window must be a **whole number of milliseconds** — the scripts use `TIME` in ms and `PEXPIRE` in ms, so nanosecond precision would be silently lost;
- pre-serialization of `limit`, `window`, `ttl` to `String` once per instance, so the hot path does no formatting beyond the time override.

---

## 4. `LuaScript` — the script-caching state machine

This is the piece that makes Lua practical:

```java
private final String source;      // loaded from classpath once, per class
private volatile String sha;      // SCRIPT LOAD result, cached per JVM

List<Object> run(...) {
    String digest = sha;
    if (digest == null) digest = sha = commands.scriptLoad(source);   // cold path
    try {
        return commands.evalsha(digest, ScriptOutputType.MULTI, keys, args);
    } catch (RedisNoScriptException e) {
        digest = sha = commands.scriptLoad(source);                   // recovery path
        return commands.evalsha(digest, ScriptOutputType.MULTI, keys, args);
    }
}
```

States:

| State | Trigger | Behaviour |
|---|---|---|
| cold | first call in this JVM | `SCRIPT LOAD` (sends whole source) + `EVALSHA` = 2 RTT |
| warm | every later call | `EVALSHA` only = 1 RTT |
| NOSCRIPT | Redis restart, failover, `SCRIPT FLUSH`, `SCRIPT LOAD` eviction | reload + retry exactly once |

Why it matters:

- The script is obtained with `LuaScript.class.getResourceAsStream("/lua/...")` and read as UTF-8 — resource is packaged into the jar (`target/classes/lua/` confirms), so no external file dependency.
- `SCRIPT LOAD` is idempotent: it returns the same SHA1 for identical source. If several threads hit the cold path simultaneously they may each load, but all get the same digest; the only cost is redundant uploads.
- `sha` is `volatile` but not synchronized — deliberate: racy duplicate `SCRIPTLOAD` is harmless, and no lock is taken on the hot path.
- The `NOSCRIPT` retry is what makes the limiter survive `SCRIPT FLUSH` — there is an explicit test for it (`survivesScriptCacheFlush`).
- Failure mode not handled: if Redis is down, the Lettuce `RedisException` propagates. There is no `onError=ALLOW|DENY` policy in this module (the starter's `Fortress4jProperties.OnError` is declared but nothing consumes it yet).

---

## 5. Fixed-window pipeline (`fixed_window.lua`)

**State**: one Redis hash per key — `{ count, start }`. No sorted sets, no per-request entries. O(1) memory per key.

**Algorithm** (all inside the atomic script):

1. **Time**: `ARGV[4]` if ≥ 0 (tests), otherwise `TIME` → `sec*1000 + floor(micros/1000)`. Server clock is authoritative, so N application instances agree even if their host clocks drift.
2. **Load**: `HMGET key count start`.
3. **Window bootstrap / rollover**: if no state, or `now - start >= window`, reset `count = 0`, `start = now`. Windows are **anchored to the first request**, not to epoch boundaries.
4. **Clock-step-back guard**: if `now < start`, clamp `now = start` — avoids a negative elapsed time and a bogus `resetAfter`.
5. **Decide**: `resetAfter = start + window - now`; if `count < limit` → `count++`, `allowed = 1`, `retryAfter = 0`; else deny with `retryAfter = resetAfter`.
6. **Write only on allow**: `HSET count start` + `PEXPIRE ttl` (TTL = one window). Denied calls are pure reads, so they cannot extend a window or keep a key alive — verified by `deniedRequestsDoNotExtendTheWindow`.
7. **Return** `{ allowed, limit - count, retryAfter, resetAfter }`.

Consequences baked into the design (and into the tests):

- **Exactly `limit` requests per window**, no more (`allowsExactlyLimitThenDenies`).
- Classic boundary burst: up to 2× the limit across an edge. This is *documented as a known trade-off* in `boundaryBurstIsAllowedKnownFixedWindowTradeOff`, not treated as a bug.
- `retryAfter` on denial = time left in the window (`retryAfterIsTimeLeftInWindow`).
- `remainingRequests` is `limit - count`, so it reaches 0 on the last allowed call.

**Memory bound**: key lives at most ~1 window after the last allowed request, then Redis evicts it. No janitor thread anywhere.

---

## 6. Sliding-window pipeline (`sliding_window.lua`)

This is a **two-bucket weighted sliding window** (the standard Cloudflare-style approximation), not a log of timestamps.

**State**: hash `{ idx, cur, prev }` where `idx = floor(now / window)`.

**Algorithm**:

1. **Time** as above, then `idx = floor(now / window)` — windows here are **aligned to epoch multiples**, unlike the fixed-window script and unlike core's in-memory variant. That alignment is what makes the weighting deterministic across instances.
2. **Migrate stored state**:
   - nothing stored → `cur = prev = 0`
   - `idx == sidx` → same window, keep
   - `idx == sidx + 1` → `prev = cur; cur = 0` (one window passed)
   - `idx > sidx + 1` → `prev = cur = 0` (gap ≥ 2 windows, old traffic irrelevant)
   - `idx < sidx` → clock stepped back; stay in the stored window
3. **Weight the previous window**: `elapsed = now - idx*window`, `weightedPrev = floor(prev * (window - elapsed) / window)`. At the start of a window the previous window counts 100%; by the end it counts 0%.
4. **Decide**: `weightedPrev + cur < limit` → increment `cur`, allow. Otherwise deny.
5. **`retryAfter` is exact, not "wait for the boundary"**: default is `window - elapsed`, but if room opens earlier because `prev` is decaying, solve for the first millisecond `e` where `floor(prev*(window-e)/window) + cur < limit`, i.e. `e = floor(window - need*window/prev) + 1`. The test `retryAfterIsExactWhenRoomOpensInsideTheWindow` asserts `retryAfter == 1`. This is the nicest detail in the whole module — most sliding-window implementations return a pessimistic boundary wait.
6. **Report**: `used = floor(prev*(window-elapsed)/window) + cur`; `remaining = max(0, limit - used)`; `resetAfter` = time until everything currently counted has aged out (`cur > 0` → rest of this window **+ one full window**; else `window - elapsed`).
7. **Write only on allow**, TTL = **2 windows**, which is exactly how long a `prev` bucket can remain relevant.

Why two buckets and not a sorted set: constant memory, constant time, no cleanup of individual timestamps, and the error is bounded by the window approximation. Tests pin the trade-off: `noBoundaryBurstUnlikeFixedWindow` and `previousWindowCountsProportionally` (half-way through, exactly 5 of 10 slots free).

Guards in the Java constructor exist because Lua 5.1 numbers are doubles:

- window must be whole ms and ≤ 180 days (TTL is 2× window and must stay representable);
- `limit * windowMs ≤ 2^53` — otherwise integer arithmetic in Lua loses exactness.

---

## 7. Token bucket pipeline (`token_bucket.lua` + `RedisTokenBucketRateLimiter`)

`token_bucket.lua` is a complete, self-contained implementation:

- state hash `{ tokens, last_refill }`, bucket starts full;
- `elapsed/refillInterval` → number of refill intervals; if enough intervals have passed to reach capacity, snap to full and rebase `last_refill = now`; otherwise add `intervalElapsed * refillAmount` and advance `last_refill` by whole intervals only (so partial intervals are not lost);
- deny path computes time to the **next** refill boundary, `resetAfter` estimates time to a completely full bucket;
- writes + TTL (`max(1000, resetAfter + 2*refillInterval)`) only when a token is consumed.

`RedisTokenBucketRateLimiter` is the adapter that drives it:

- default prefix `fortress4j:tb:`; key = prefix + mapper; same 6-arg package-private constructor pattern for tests;
- `TokenBucketConfig` is **nanos**-based while the script is **ms**-based, so the constructor converts and rejects anything that is not a whole number of milliseconds (`rejectsSubMillisecondIntervals`);
- `refillAmount` is clamped to `min(refillAmount, bucketSize)` before it becomes ARGV — a refill larger than the bucket can only fill it;
- defensive limits: bucket size ≤ `Integer.MAX_VALUE`, and the time to full must keep the key TTL under 365 days (`MAX_TTL_MS`), which also keeps the whole calculation far inside Lua's 2^53 exact-integer range;
- reply mapping is identical to the other adapters: `{allowed, remainingTokens, retryAfterMs, resetAfterMs}` → `RateLimitResult`.

---

## 8. Time model — the subtle part

There are **two clocks in play**, and the design is deliberate about which one decides:

| Purpose | Source | Why |
|---|---|---|
| Limiting decision | Redis `TIME` | all app instances share one clock; no skew, no NTP drift between pods |
| Absolute `resetAt` in the result | injected `Clock` (client) | the caller wants an `Instant` in its own timeline |
| Test determinism | `LongSupplier` override in `ARGV[4]` | freeze/advance time without sleeping |
| Ledger | `RateLimitResult.resetAt = clock.instant() + resetAfterMs` | server computes the *delta*, client supplies the *base* |

This is why the tests can use `Clock.fixed(2026-01-01)` while the fake epoch time starts at `1_000_000` ms (1970-01-01T00:16:40Z) without contradiction: only deltas cross the boundary. It also means `resetAt` inherits the client clock's absolute accuracy — if your host clock is off by a minute, `resetAt` is off by a minute, while the actual limiting stays correct.

Test-only overrides are the reason both adapters have a **package-private 6-arg constructor** (`clock`, `serverTimeOverrideMillis`) alongside the two public ones. Production callers cannot inject a fake time source; tests in the same package can.

---

## 9. Concurrency and failure model

- **Atomicity** comes from Redis: a script is executed as a single command; no other command interleaves. This is why `count++` and the decision can be in the same script without `WATCH`/`MULTI` or distributed locks.
- **Multi-instance safety**: all instances hit the same key and the same server-side clock → the limit is global, not per-JVM. The in-memory core algorithms are per-process; this module is the horizontal-scaling answer.
- **Java-side thread safety**: `connection.sync()` is obtained once per limiter; Lettuce's sync API is thread-safe and auto-flushing, so one limiter instance can be shared. Proved by `concurrentCallsNeverExceedLimit`: 16 threads × 2,000 calls, exactly `limit` allowed, no lock in user code.
- **Single key per call** → no cross-slot problem in Redis Cluster and no multi-key atomicity problem.
- **Cluster caveat**: `SCRIPT LOAD` has no key, so on a cluster connection it is not routable by slot; `EVALSHA` is routed by key. If the script is loaded on a different node than the one serving the key, the single retry can still miss. A cluster-aware deployment would need per-node loading (or `EVALSHA` with a keyed routing and a retry loop). Single-node/primary-replica (the tested setup) is fine.
- **No timeouts/retries around Redis errors** in the adapters; the starter's `fortress4j.redis.timeout` property is declared but unused here.

---

## 10. Test pipeline

All three test classes are end-to-end against a real Redis in Docker:

```
@Testcontainers(disabledWithoutDocker = true)
  RedisContainer("redis:8.8.4-alpine")        // fixed-window test
  RedisContainer("redis:8.8-alpine")          // sliding-window test  ← version drift
  RedisContainer("redis:8.8.4-alpine")        // token-bucket test
      │
  RedisClient.create(uri) → StatefulRedisConnection
      │
  flushall() before each test
      │
  limiter built through the package-private ctor with
      Clock.fixed(2026-01-01T00:00:00Z) + AtomicLong timeMs (starts at 1_000_000)
```

What the suite actually proves, beyond the happy path:

| Test | Property |
|---|---|
| `allowsExactlyLimitThenDenies` | off-by-one correctness of `count < limit` |
| `retryAfterIsTimeLeftInWindow` / `retryAfterIsBoundary...` | retry arithmetic in ms |
| `resetAtIsEndOfWindow` / `resetAtIsWhenEverythingHasAgedOut` | `resetAfter` semantics differ per algorithm, as designed |
| `deniedRequestsDoNotExtendTheWindow` | read-only deny path |
| `keyGetsATtl` / `keyGetsATtlOfTwoWindows` | memory bound; fixed=1×window, sliding=2×window |
| `survivesScriptCacheFlush` | the `NOSCRIPT` recovery path |
| `boundaryBurst...` / `noBoundaryBurst...` | the two algorithms' trade-offs are pinned, not incidental |
| `rejectsInvalidConfig` / `rejectsConfigsRedisCannotRepresent` | fail-fast validation, incl. Lua double precision |
| `concurrentCallsNeverExceedLimit` | atomicity under 16 threads / 2k calls |

Because the time override is an ARGV, tests are deterministic and run in milliseconds rather than sleeping through real windows. The token-bucket suite additionally reads the state hash directly to prove refill bookkeeping (`last_refill` rebasing and boundary preservation). `surefire-reports/` shows all three suites passing on the last full build.

---

## 11. Build pipeline

- Parent POM: `maven.compiler.release=25`, UTF-8, `dependencyManagement` for core/redis/starter, Lettuce `6.5.5.RELEASE`, surefire `3.5.2` (needed for JUnit 5), Testcontainers + JUnit BOMs.
- Module: `fortress4j-core` + `lettuce-core` compile scope; `testcontainers-redis:3.0.1` (hard-coded version, not managed by the parent), `testcontainers:junit-jupiter`, `junit-jupiter`, slf4j, logback (test).
- Resources: `src/main/resources/lua/*.lua` are copied verbatim to `target/classes/lua/` and become classpath resources; `getResourceAsStream("/lua/fixed_window.lua")` resolves from the jar.
- Jar manifest: `Automatic-Module-Name: com.github.fortress4j.redis` → module name `com.github.fortress4j.redis` on the module path.
- Typical invocation: `mvn -pl fortress4j-redis -am test`. Docker is required; without it `disabledWithoutDocker = true` skips the suites rather than failing.

---

## 12. Observations worth acting on

1. **Token bucket breadth**: the adapter and its 23-test suite are now present, so `mvn clean` no longer leaves `token_bucket.lua` stranded. The nanos/millis mismatch between `TokenBucketConfig` and the script is resolved in the adapter constructor, which rejects sub-millisecond intervals instead of rounding them silently.
2. **Sliding-window semantics diverge between backends**: Redis aligns windows to epoch multiples (`floor(now/window)`) and computes `resetAt` as "everything aged out" (up to 2 windows); `fortress4j-core`'s `SlidingWindowRateLimiter` anchors windows at first request and sets `resetAt` to the current window end. Same interface, different observable behaviour — a portability trap if someone swaps the memory backend for Redis.
3. **`resetAt` inherits client-clock skew** (server supplies only deltas). If that matters, return the server-computed absolute time (`TIME` + delta) as a separate field, or document it.
4. **Cold-start thundering herd**: N threads can each `SCRIPT LOAD` because `sha` is not synchronized. Harmless functionally; a `synchronized` cold path or a preload in the constructor (`SCRIPT EXISTS`/`SCRIPT LOAD`) would remove the burst and the first-call latency spike.
5. **Cluster safety** is unproven: one `SCRIPT LOAD` + one retry is enough on a single node, not necessarily on a cluster. Worth documenting "single-node/primary-replica only" until addressed.
6. **No error policy**: Redis outage propagates as an exception. `Fortress4jProperties.OnError` (`ALLOW`/`DENY`) exists in the starter but nothing implements it.
7. **Minor consistency**: sliding casts `remaining` to `int` while `RateLimitResult` takes `long`; both tests use different Redis image tags; `testcontainers-redis` version is pinned in the module rather than the parent; `Main.java` is scaffolding noise; the commented-out `GenericContainer` in the fixed-window test is dead code.

---

## 13. The pipeline in one line per stage

> **`tryAcquire(key)`** → namespace the key → snapshot client `now` → **`LuaScript.run`** → `EVALSHA` cached SHA (loading it on cold start, reloading on `NOSCRIPT`) → **Redis** executes `TIME` + `HMGET` + window rollover + weighted count + conditional `HSET`/`PEXPIRE` atomically → 4-element integer reply → Java parses `{allowed, remaining, retryAfter, resetAfter}` → `resetAt = now + resetAfter` → `RateLimitResult`.

The design's core idea is worth stating explicitly: **the Java adapter is only translation and validation; the algorithm is the Lua script, and Redis's single-threaded script execution is the concurrency control.** That is why the module needs no locks, no distributed-lock library, and no background cleanup, and why its only real correctness risks are configuration limits (Lua doubles, ms granularity) and deployment topology (cluster, clock skew), not race conditions.
