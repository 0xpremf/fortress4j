# Fortress4j – Project Overview

## 1. Project Summary

**Fortress4j** is a Java/Maven multi-module library project for rate limiting. It provides in-memory and Redis-backed implementations of common rate-limiting algorithms, a small shared API/model layer, example usage, and a placeholder testkit module.

- **Group/Version:** `com.github.fortress4j:fortress4j-parent:0.1.0-SNAPSHOT`
- **Build:** Maven (multi-module reactor)
- **Java level:** `25` (`maven.compiler.release` in root POM)
- **CI:** GitHub Actions workflow (`.github/workflows/ci.yml`) runs `mvn clean test` on `v2` pushes/PRs using Temurin JDK 25
- **Repository state:** Git repo present (`.git/` exists). Current branch is `v2-testkit`. `README.md` currently contains only the project title (`# fortress4j`, 30 bytes stored as UTF-16LE — which is why naive UTF-8 readers treat it as a binary file). `errors.md` documents a set of previously identified issues and fixes.
- **Verified build status:** `mvn -B test` succeeds on JDK 25.0.2 / Maven 3.9.16: core 21 tests passed, examples 1 test passed, redis 46 integration tests passed (Testcontainers/Docker available), testkit has no tests.

## 2. Module and Directory Structure

### 2.1 Root
- `pom.xml` – Parent POM: declares modules, common properties, dependency management (core/redis modules, Lettuce, SLF4J/Logback, JUnit BOM, Testcontainers BOM), and Surefire plugin management.
- `README.md` – 30-byte UTF-16LE file containing only the title `# fortress4j`; no substantive documentation.
- `errors.md` – Narrative log of identified/fixed compilation, runtime, algorithmic, and test issues.
- `.github/workflows/ci.yml` – CI pipeline for branch `v2`.
- `.idea/`, `.vscode/` – IDE/editor metadata.
- `target/classes/...` – Root-level compiled artifacts present (appears stale/partial; contains only fixed-window-related classes, not a full module build output).

### 2.2 `fortress4j-core`
Core library module with **no runtime dependencies** (test dependencies only).

**Purpose:** Defines rate-limiter contracts, result/config/state models, in-memory storage, and in-process algorithm implementations.

**Key paths:**
- `src/main/java/com/github/fortress4j/models/`
  - `RateLimiter.java` – Generic interface: `RateLimitResult tryAcquire(K key)`
  - `RateLimitResult.java` – Record: `(boolean allowed, long remainingRequests, long retryAfter, Instant resetAt)`
    - `retryAfter` is in milliseconds.
- `src/main/java/com/github/fortress4j/config/`
  - `RateLimiterConfig.java` – Marker interface
  - `FixedWindowConfig.java` – `(int limit, Duration windowSize)` with validation; overload ctor `(int limit, long windowSizeMillis)`
  - `SlidingWindowConfig.java` – `(int limit, Duration windowSize)` with validation
  - `TokenBucketConfig.java` – `(long bucketSize, long refillAmount, long refillIntervalNanos)` with validation and `fullRefillNanos()` helper
- `src/main/java/com/github/fortress4j/states/`
  - `FixedWindowState.java` – Mutable state: `requestCount`, `windowEnd`; supports reset with explicit `now` or `Instant.now()`
  - `SlidingWindowState.java` – Mutable state: `prevWindowCount`, `currentWindowCount`, `currentWindowStartTime`
  - `TokenBucketState.java` – Mutable state: `currentTokens`, `lastRefillTime` (nanos)
- `src/main/java/com/github/fortress4j/storage/`
  - `Storage.java` – Interface: `V compute(K key, BiFunction<K,V,V> remappingFunction)`
  - `InMemoryStorage.java` – `ConcurrentHashMap`-backed implementation delegating to `ConcurrentHashMap.compute`
- `src/main/java/com/github/fortress4j/algorithm/`
  - `Algorithm.java` – Enum: `TOKEN_BUCKET`, `FIXED_WINDOW`, `SLIDING_WINDOW_COUNTER`, `SLIDING_WINDOW_LOG`
  - `fixedwindow/FixedWindowRateLimiter.java`
  - `slidingWindow/SlidingWindowRateLimiter.java` (package name uses lowercase `w`)
  - `tokenBucket/TokenBucketRateLimiter.java`
- `src/main/java/com/github/fortress4j/Main.java` – Sample/template main class (not part of library API)
- `src/main/java/com/github/fortress4j/exception/` – Directory exists but contains no classes
- `pom.xml` – JUnit Jupiter (test) and JUnit 4 (test) dependencies; surefire and jar plugins configured; `Automatic-Module-Name: com.github.fortress4j.core`

**Tests (`src/test/java`):**
- `FixedWindowRateLimiterConcurrencyTest.java` – Fixed-window behavior and concurrency correctness (fixed clock)
- `SlidingWindowRateLimiterTest.java` – Sliding-window limit enforcement, per-user isolation, concurrency correctness
- `com/github/fortress4j/algorithm/tokenBucket/TokenBucketRateLimiterTest.java` – Extensive token-bucket behavior, refill semantics, edge cases, overflow handling, concurrency and ticker behavior

### 2.3 `fortress4j-redis`
Redis-backed rate limiter module using **Lettuce** and **atomic Lua scripts**.

**Purpose:** Distributed rate limiting implementations equivalent in intent to core algorithms, executed server-side in Redis.

**Key paths:**
- `src/main/java/com/github/fortress4j/redis/`
  - `LuaScript.java` – Loads Lua source from classpath resource, caches SHA via `SCRIPT LOAD`, executes with `EVALSHA`, reloads/retries once on `RedisNoScriptException`
  - `RedisFixedWindowRateLimiter.java` – Fixed-window limiter over Redis hash state
  - `RedisSlidingWindowRateLimiter.java` – Sliding-window counter limiter over Redis hash state
  - `RedisTokenBucketRateLimiter.java` – Token-bucket limiter over Redis hash state
- `src/main/java/com/github/fortress4j/Main.java` – Simple demo/main class
- `src/main/resources/lua/`
  - `fixed_window.lua`
  - `sliding_window.lua`
  - `token_bucket.lua`
- `pom.xml` – Depends on `fortress4j-core` and `lettuce-core`; test deps include Testcontainers Redis/JUnit Jupiter, Logback classic (test), and SLF4J API
- `src/test/java/com/github/fortress4j/redis/`
  - `RedisFixedWindowRateLimiterTest.java`
  - `RedisSlidingWindowRateLimiterTest.java`
  - `RedisTokenBucketRateLimiterTest.java`
  - Integration-style tests using Testcontainers (`@Testcontainers(disabledWithoutDocker = true)`), Redis container image `redis:8.8.4-alpine` or `redis:8.8-alpine`
- `src/test/resources/logback-test.xml` – Test logging config (reduces Lettuce/Netty noise)

### 2.4 `fortress4j-examples`
Example consumer module.

- Depends on `fortress4j-core` (+ JUnit Jupiter for tests)
- `src/main/java/com/github/fortress4j/examples/BasicUsageExample.java` – Demonstrates fixed window, token bucket, and sliding window in-memory usage
- `src/test/java/com/github/fortress4j/examples/BasicUsageExampleTest.java` – Smoke test asserting example `main` does not throw

### 2.5 `fortress4j-testkit`
Placeholder/scaffold module.

- `pom.xml` – Declares Java 25 source/target properties; no dependencies or plugins beyond parent
- `src/main/java/com/github/fortress4j/Main.java` – Template code using preview-style constructs (`IO.println`, instance `main` without standard signature)
- No meaningful testkit utilities or tests present

## 3. Core Design and Behavior

### 3.1 Public API shape
- **Entry point:** `RateLimiter<K>#tryAcquire(K key)` returns `RateLimitResult`
- **Result contract:** `allowed`, `remainingRequests`, `retryAfter` (ms), `resetAt` (`Instant`)
- **State management (core):** keyed mutable state stored in `Storage<K,V>` and updated atomically per key via `compute(...)`
- **Clock/timing injection:** core limiters accept injectable clocks/tickers for deterministic behavior in tests

### 3.2 Fixed Window (in-memory)
- Config: `limit`, `windowSize` (`Duration`)
- State: request count and window end instant
- On acquire:
  - Initializes or resets window when absent/expired (`now >= windowEnd` treated as expired)
  - Rejects when `requestCount >= limit` with `retryAfter = max(0, windowEnd-now)` ms
  - Accepts otherwise, increments count, computes remaining/reset
- Implementation is atomic per key through `InMemoryStorage.compute` (`ConcurrentHashMap.compute`)

### 3.3 Sliding Window Counter (in-memory)
- Config: `limit`, `windowSize`
- State: previous/current window counts and current window start
- Uses weighted estimate: `weight * prevWindowCount + currentWindowCount`, where `weight` is fraction of previous window still relevant
- Advances windows based on elapsed time; if >1 window passed, previous count is dropped
- Accepts when `estimate < limit` (strictly less than limit), then increments current count
- Returns `remaining = max(0, limit - ceil(estimatedRequests))`
- Initial window start is set to `now` (not epoch-aligned in current implementation)

### 3.4 Token Bucket (in-memory)
- Config: `bucketSize`, `refillAmount`, `refillIntervalNanos`
- State: `currentTokens`, `lastRefillTime` (nanos from injected `LongSupplier` ticker)
- Refill logic:
  - Computes elapsed intervals since `lastRefillTime`
  - If bucket can be fully refilled by elapsed time, sets tokens to full and moves refill boundary to `nowNanos`
  - Otherwise adds `intervalElapsed * refillAmount` and advances boundary by completed intervals only (preserves partial interval progress)
- Consumes 1 token if available
- `retryAfter`: time until next refill boundary when denied
- `resetAt`: estimated time until bucket becomes full again (based on remaining deficit and refill cadence), with overflow/clamping safeguards
- Rejects negative elapsed time as `IllegalStateException` ("ticker moved backwards or invalid state")
- Ticker is read inside `storage.compute(...)`

### 3.5 Redis implementations
- **Common pattern:** build Redis key as `keyPrefix + keyMapper.apply(key)`, execute Lua script with `EVALSHA`/load fallback, parse result array `[allowed, remaining, retryAfterMs, resetAfterMs]`, compute `resetAt` from client `clock.instant() + resetAfterMs`
- **Time source:** Lua scripts use Redis `TIME` by default, with optional millisecond override argument for tests (`-1` means use server clock)
- **Config constraints (Redis-specific):**
  - Windows/refill intervals must be whole milliseconds (sub-ms rejected)
  - Sliding window: max window 180 days and `limit * windowMs` must stay within exact JS/Lua number precision bound (`<= 2^53`)
  - Token bucket: bucket size must be `<= Integer.MAX_VALUE`; refill amount is capped to bucket size for arithmetic; total refill/TTL horizon constrained (rejects overly large refill durations)
- **Scripts:**
  - `fixed_window.lua`: hash `count,start`; resets on first use or window expiry; writes state/TTL only on allowed requests
  - `sliding_window.lua`: hash `idx,cur,prev`; aligned window index math; handles gaps and backward clock; computes proportional previous-window contribution and exact retry timing in some cases; writes only on allowed requests
  - `token_bucket.lua`: hash `tokens,last_refill`; refill/consume logic with boundary preservation; denied requests do not write or refresh TTL; allowed requests persist and set expiry

## 4. Build, Tests, and CI

- **Parent dependency management:** centralizes versions for modules, Lettuce `6.5.5.RELEASE`, SLF4J API `2.0.16`, Logback `1.5.34` (managed), JUnit BOM `5.11.3`, Testcontainers BOM `1.21.4`
- **Surefire:** managed at `3.5.2` (required for JUnit 5 discovery/execution)
- **Core tests:** JUnit Jupiter-based tests covering logic, edge cases, and concurrency for in-memory limiters
- **Redis tests:** JUnit Jupiter + Testcontainers integration tests validating Lua/script behavior, TTLs, clock handling, key isolation/prefixing, script flush recovery, config validation, and concurrency under Redis atomicity
- **Examples test:** smoke execution of example main method
- **CI:** runs all tests on Ubuntu with JDK 25 and uploads surefire XML reports for `v2`

## 5. Existing Bugs and Issues (Current)

> **Build/test verification:** `mvn -B test` was run against this checkout and passed (core 21, examples 1, redis 46 via Testcontainers, testkit 0). No failing tests or compile failures were observed. The items below are correctness risks, behavioral inconsistencies, and quality/maintenance defects found by code inspection.
>
> Severity labels: **High** = correctness risk that can produce wrong limiting behavior, **Medium** = API/design or maintainability issue with practical impact, **Low** = cleanup/documentation/quality issue.

### 5.1 High severity

1. **In-memory and Redis sliding-window implementations use different window-boundary semantics**
   - **Evidence:** `RedisSlidingWindowRateLimiter` / `sliding_window.lua` align windows to absolute multiples of the window size (`idx = floor(now / window)`). The in-memory `SlidingWindowRateLimiter` anchors the first window to the time of the first request (`new SlidingWindowState(now)`), then advances the stored start by whole window multiples. It never epoch-aligns the start.
   - **Impact:** The same config/key can yield different `remaining`, `retryAfter`, and carry-over behavior between the in-memory and distributed implementations, especially at cold start or after idle gaps. This is a real behavioral parity/correctness concern if both backends are expected to implement the same algorithm. (Current tests only validate each implementation separately; none compare cross-backend semantics.)

### 5.2 Medium severity

2. **Core limiter constructors accept concrete `InMemoryStorage` instead of `Storage` interface (API/design inconsistency)**
   - **Evidence:**
     - `FixedWindowRateLimiter` field is `Storage<K, FixedWindowState>` but both constructors require `InMemoryStorage<K, FixedWindowState>`.
     - `SlidingWindowRateLimiter` stores and requires `InMemoryStorage<...>` directly.
     - `TokenBucketRateLimiter` stores and requires `InMemoryStorage<...>` directly.
   - **Impact:** Prevents consumers from supplying alternative/custom `Storage` implementations despite the abstraction existing; reduces extensibility and makes the API less consistent with its own storage interface.

3. **`Algorithm` enum is unused and declares an unimplemented algorithm**
   - **Evidence:** `Algorithm` contains `SLIDING_WINDOW_LOG`, but there is no corresponding implementation/package/class in core or redis modules. A repository-wide search also finds no references to `Algorithm` outside its own declaration.
   - **Impact:** Misleading public surface area; callers may expect support that does not exist, and dead API increases maintenance cost.

4. **Token bucket capacity type/limit mismatch between core and Redis implementations**
   - **Evidence:** `TokenBucketConfig`/`TokenBucketState` use `long` token counts; in-memory `TokenBucketRateLimiter` operates on `long` values. `RedisTokenBucketRateLimiter` rejects configs where `bucketSize > Integer.MAX_VALUE` and caps refill amount to bucket size for Lua arithmetic concerns.
   - **Impact:** Valid core configurations may be rejected by the Redis backend, creating behavioral/API parity gaps between in-memory and distributed implementations.

5. **Redis module dependency/versioning is internally inconsistent with root dependency management intent**
   - **Evidence:** `fortress4j-redis/pom.xml` declares `ch.qos.logback:logback-classic` with an explicit `<version>1.6.3</version>` (test scope), overriding root-managed `1.5.34`. It also declares `org.slf4j:slf4j-api` without scope (defaults to compile) even though it is primarily needed alongside logging bindings in tests. Additionally, `errors.md` claims Testcontainers 1.20.4/SLF4J 1.7.36 were involved, but the root POM now manages Testcontainers 1.21.4 and SLF4J 2.0.16 — the document is describing an older state.
   - **Impact:** Can cause confusing dependency resolution and classpath/logging behavior differences from the rest of the reactor; makes maintenance harder (especially alongside Lettuce/Netty logging).

6. **`fortress4j-core` includes unused JUnit 4 test dependency**
   - **Evidence:** `fortress4j-core/pom.xml` includes `junit:junit:4.13.1` (test) while all tests in the module use JUnit Jupiter APIs and Surefire 3.5.2 is configured.
   - **Impact:** Unnecessary dependency surface and potential confusion in IDE/test execution; no functional value evident in current tests.

### 5.3 Low severity / quality and maintenance issues

7. **Project documentation is effectively missing (and README encoding is tool-unfriendly)**
   - **Evidence:** Root `README.md` is a 30-byte UTF-16LE file containing only the title `# fortress4j`. UTF-8-based tooling may classify it as binary and fail to display it.
   - **Impact:** No canonical usage/build/concept documentation for users or contributors (despite non-trivial behavior and module split).

8. **`errors.md` is stale/inaccurate relative to current code in several stated areas**
   - **Evidence:** `errors.md` claims a compatibility alias class (`RedisFixedRateLimiterTest extends RedisFixedWindowRateLimiterTest`) was created; the current test file only declares `RedisFixedWindowRateLimiterTest` (no alias). It also describes older constructor/type/version issues that appear resolved in the current source/POMs (e.g., `retryAfter` is consistently `long` now; Lua files are under `src/main/resources/lua`).
   - **Impact:** Historical document can mislead reviewers about current state; should be treated as a changelog/log, not current truth.

9. **`fortress4j-testkit` is an empty placeholder module**
   - **Evidence:** `fortress4j-testkit/src/main/java/com/github/fortress4j/Main.java` is generated IntelliJ template code (`IO.println`, non-standard instance `main`) and the module has no testkit utilities, tests, dependencies, or plugins. It does compile and package successfully under JDK 25 (verified), so this is not a build failure — just unfinished scaffolding.
   - **Impact:** Adds reactor complexity and an artifact with no functionality; consumers may expect test utilities based on the module name.

10. **Empty `exception` package and template `Main` classes add noise**
    - **Evidence:** `fortress4j-core/.../exception/` is empty. `fortress4j-core/Main.java` and `fortress4j-redis/Main.java` are sample/demo code rather than library components.
    - **Impact:** Minor package/API clutter and potential confusion about intended extension points.

11. **Stale build artifacts are present in the workspace**
    - **Evidence:** `target/` directories exist at root and in modules; the root `target/classes` contains a partial subset of classes that does not match the full module build.
    - **Impact:** Can confuse manual inspection/search results and may not reflect current source; CI/build reproducibility is better when generated outputs are excluded.

12. **Test quality/coverage gaps in examples and cross-backend behavior**
    - **Evidence:** `BasicUsageExampleTest` only asserts `BasicUsageExample.main(...)` does not throw. There are no tests asserting that in-memory and Redis limiters produce equivalent results for the same inputs, which is why the sliding-window semantic divergence above is not caught.
    - **Impact:** Provides smoke coverage only; does not validate documented example output or cross-backend parity.

13. **CI is scoped to branch `v2` only**
    - **Evidence:** `.github/workflows/ci.yml` triggers on `push`/`pull_request` to `v2` (plus manual dispatch). The current local branch is `v2-testkit`.
    - **Impact:** Work on other branches (including `v2-testkit`, `main`) does not automatically run CI unless a PR targets `v2`, risking untested merges.

## 6. Notable Implementation Observations (Non-bug)

- Core in-memory operations rely on `ConcurrentHashMap.compute(...)` per key for atomic updates; limiter logic mutates state inside the remapping function and captures result values via atomic/reference holders.
- In-memory fixed/sliding/token bucket implementations inject clocks/tickers (or default to system UTC/nanoTime), enabling deterministic tests.
- Redis scripts intentionally avoid writes on denied requests in several cases to reduce unnecessary state churn/TTL extension (documented and tested behavior).
- `errors.md` provides useful historical context for prior fixes (type mismatches, Lua script/resource issues, retry/reset calculations, SLF4J binding conflicts, etc.), many of which are reflected as fixed in the current source.

## 7. Overall Assessment

The project has a clear modular structure and implements the core pieces of a rate-limiting library (shared API, in-memory algorithms, Redis/Lua-backed variants, and integration/unit tests). It builds and its full test suite passes on JDK 25 (core 21, examples 1, redis 46). The main current concerns are: (1) **sliding-window semantics differ between in-memory and Redis implementations** (epoch-aligned vs first-request-anchored windows), which can produce different limiting/reset behavior; (2) **API/design inconsistencies** (concrete `InMemoryStorage` instead of `Storage`, unimplemented `SLIDING_WINDOW_LOG` enum, token-capacity parity gap); (3) **dependency hygiene** (Logback version override, compile-scoped SLF4J, unused JUnit 4); and (4) **documentation/scaffolding gaps** (minimal README, empty testkit placeholder, stale `errors.md`). The Redis module shows comparatively mature handling of atomicity, TTL behavior, clock rollback, and config validation in both code and tests.
