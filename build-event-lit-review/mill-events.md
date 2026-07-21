# Mill Event Hooks

How to react to things that happen during a Mill build: what event surfaces exist today, what interfaces they expose, and — critically — where you can plug an implementation into the runtime.

Source references point at the Mill source tree (`com-lihaoyi/mill` on GitHub, cloned locally at `~/code/mill`). Line numbers reference Mill 1.x main.

> **Headline finding.** Mill has **no first-class, user-registrable event listener mechanism** equivalent to Maven's `EventSpy`, Gradle's `BuildEventsListenerRegistry`, or Bazel's `BlazeModule` / EventBus. There are several *observation surfaces* (a `Logger`, a `TestReporter`, a `CompileProblemReporter`, a post-hoc `ExecutionResults`, and a BSP server), but no seam where a jar dropped on the classpath is automatically wired into task lifecycle. Anything spy-like must be constructed by wrapping the `Evaluator` or patching the execution engine. §6 details the concrete seams.

---

## 1. What can be captured today

| Surface | Real-time? | Captures | Wire path |
|---|---|---|---|
| **`Logger` hierarchy** | yes | free-form log strings (info/warn/error/debug/ticker) | tasks emit via `TaskCtx.log`; centrally routed |
| **Chrome trace** (`out/mill-chrome-profile.json`) | yes, background thread | task name, thread ID, start/end timestamp in μs, CPU load counters | `PromptLogger.beginChromeProfileEntry` → `ChromeProfile` |
| **Mill profile** (`out/mill-profile.json`) | per-task, post-completion | task label, wall duration ms, cache hit/miss, `valueHashChanged`, upstream deps, `inputsHash` / `previousInputsHash` | `profileLogger.log(...)` in `Execution.scala:359` |
| **`ExecResult` in `ExecutionResults`** | post-hoc | Success/Skipped/Aborted/Failure/Exception (with `Throwable` + `OuterStack`) for **every** task | returned from `Evaluator.execute(...)` |
| **`TestReporter`** | yes | `sbt.testing.Event` — test class/method, status, duration, throwable | passed into `Evaluator.execute` |
| **`CompileProblemReporter`** | yes | per-file `Problem` (severity, position, message), `fileVisited`, `start`/`finish` | passed into `Evaluator.execute`; called by zinc bridge |
| **BSP notifications** | yes, external | `TaskStart`/`TaskProgress`/`TaskFinish`/`PublishDiagnostics` — but **only for compile & test**, not for arbitrary tasks | JSON-RPC to a connected BSP client |

Notable **absences** compared to Maven/Gradle/Bazel:
- No "session started" / "session ended" event a listener can subscribe to.
- No per-task "started" callback on any user-facing interface (only per-test and per-compile).
- No "dependency resolved" / "artifact downloaded" event (Coursier is used internally and emits its own logs but they're not surfaced as events).
- No published pub/sub bus.

---

## 2. Interfaces you (would) implement

### `mill.api.Logger`
`core/api/daemon/src/mill/api/daemon/Logger.scala`, lines 12–72.

Methods: `info(String)`, `warn(String)`, `error(String)`, `debug(String)`, `ticker(String)` (transient progress line), plus a `prompt: Prompt` sub-interface for the prompt/multiline area. Also exposes `withChromeProfile(text) { ... }` (line 37) — the block-scoped hook that emits chrome-trace begin/end events.

Every task's output flows through a `PrefixLogger` (`core/internal/src/mill/internal/PrefixLogger.scala:21-105`) that wraps a parent logger with the task's prefix. That's the closest thing to a per-task observation channel today.

### `mill.api.daemon.internal.TestReporter`
`core/api/daemon/src/mill/api/daemon/internal/TestReporter.scala`, lines 11–18.

```scala
trait TestReporter {
  def logStart(event: sbt.testing.Event): Unit
  def logFinish(event: sbt.testing.Event): Unit
  def logLevel: LogLevel
}
```

`sbt.testing.Event` carries the test class name, selector, status (Success/Failure/Error/Skipped/Ignored/Pending), duration, and `OptionalThrowable`.

### `mill.api.daemon.internal.CompileProblemReporter`
Interface for compilation observation:
- `start()` / `finish()`
- `logError(Problem)` / `logWarning(Problem)` / `logInfo(Problem)`
- `fileVisited(path)`

Reference implementation: `runner/bsp/worker/src/mill/bsp/worker/BspCompileProblemReporter.scala` — translates zinc problems into BSP `PublishDiagnostics` and `TaskStart`/`TaskFinish` notifications. Thread-safe via `AtomicInteger` counters and `ConcurrentHashMap`.

### `mill.api.ExecutionResults` (return value, not an interface to implement)
`core/api/src/mill/api/ExecutionResults.scala`, lines 9–45.

```scala
trait ExecutionResults {
  def results: Seq[ExecResult[Val]]                             // requested tasks
  def transitiveResults: Map[Task[?], ExecResult[Val]]          // ALL tasks
  def uncached: Seq[Task[?]]                                    // cache misses
  def transitiveFailing: Map[Task[?], ExecResult.Failing[Val]]  // failures
}
```

Every task's outcome is here, keyed by `Task[?]`. For a `Task.Named`, `task.ctx.segments` gives the fully-qualified name. This is the richest post-hoc data available *without* modifying Mill.

---

## 3. Where can you register a listener?

**Short answer: nowhere, in the sense that Maven/Gradle/Bazel mean. There is no `.mvn/extensions.xml`, no `init.gradle`, no `BlazeModule` compile-time list. Everything is either passed as an argument to `Evaluator.execute`, or observed after it returns.**

Full menu, from least invasive to most:

### 3a. Wrap `Evaluator.execute(...)` in `build.mill`
The only source-level seam that requires no engine changes.

`Evaluator.execute` (`core/eval/src/mill/eval/EvaluatorImpl.scala:328-375`) takes:
- `logger: Logger = baseLogger`
- `testReporter: TestReporter = TestReporter.DummyTestReporter`
- `reporter: Int => Option[CompileProblemReporter] = ...`

Wrap the evaluator, substitute your own `Logger` / `TestReporter` / `reporter`, and inspect `ExecutionResults` on the way out. Everything must be assembled by user code in `build.mill` — Mill will not discover it.

### 3b. Sit next to Mill as a BSP client
Run `mill --bsp` and connect a JSON-RPC client. You get `TaskStart` / `TaskFinish` / `PublishDiagnostics` for **compile and test tasks only**, plus `LogMessage`. Not a general event stream.

Wire path: `runner/bsp/worker/src/mill/bsp/worker/BspCompileProblemReporter.scala` calls `client.onBuildTaskStart/Progress/Finish` (lines 180–217).

### 3c. Post-hoc: parse the output JSONs
- `out/mill-profile.json` — per-task duration, cache status, inputs hash.
- `out/mill-chrome-profile.json` — chrome-trace with per-task timing and thread ID.

Useful for offline analysis, useless for real-time telemetry.

### 3d. What's *not* available
- No plugin discovery mechanism. Contrib modules are just Scala libraries you `import $ivy` into `build.mill`; nothing auto-loads.
- No `META-INF/services` / `ServiceLoader` in the evaluator.
- No CLI flag to inject a listener class.
- No `mill.api.Listener` / `EventBus` type — grepping the tree confirms there is none.

---

## 4. Event catalog (as it exists)

Because there is no dedicated event bus, "the catalog" is the union of:

**From `ExecResult`** (`core/api/daemon/src/mill/api/daemon/ExecResult.scala`) — per-task outcome states:
- `Success(value)`
- `Skipped` — upstream failure caused this task to skip
- `Aborted` — fail-fast aborted before this task started
- `Failure(msg, Option[Failure])` — task returned a Result.Failure
- `Exception(throwable, OuterStack)` — task threw

**From the profile logger** (per-task, after each task completes) — `label`, `millis`, `cached`, `valueHashChanged`, `dependencies`, `inputsHash`, `previousInputsHash`.

**From the chrome tracer** (per-task begin/end) — `name`, `ts` (μs), `pid`, `tid`. Plus one-per-second `Counter` events with CPU load.

**From `TestReporter`** (per test) — the full `sbt.testing.Event` shape.

**From `CompileProblemReporter`** — per-file `Problem`, plus `start` / `finish` bracketing.

**From BSP (external only)** — `BuildTaskStart` (with taskId, eventTime, message, CompileTask/TestTask data), `BuildTaskProgress`, `BuildTaskFinish` (with statusCode OK/ERROR/CANCELLED, CompileReport with error/warning counts), `PublishDiagnostics`, `LogMessage`.

There is no "session-started" or "session-ended" event, no "project-configured" event, no "artifact-resolved" event.

---

## 5. Sync / async / threading / errors

- **Parallelism.** Mill runs tasks concurrently by default (`-j` flag; defaults to one thread per core). `Execution.scala:256-261` selects a `ThreadPoolExecutor`-backed `ExecutionContext` or `RunNow` for exclusive tasks. Any observer that watches multiple tasks **must be thread-safe**.
- **Task execution is synchronous within a task.** The blocking call sits inside a `Future` (`Execution.scala:386`), and results are `Await.result(settled, Duration.Inf)`.
- **Logger writes are serialized.** `PromptLogger` uses `logLockObject.synchronized { ... }` around log writes (`PromptLogger.scala:112-114`).
- **Chrome profile writes are async.** `JsonArrayLogger` uses an `ArrayBlockingQueue` and a background writer thread (`JsonArrayLogger.scala:25-56`) — the calling thread does not block on I/O.
- **`profileLogger.log(...)` is synchronous** on the completing task's thread (`Execution.scala:359`) but very short.
- **Exception handling.** No `EventSpyDispatcher`-style try/catch around observer callbacks. If a custom `Logger` or `TestReporter` throws, the exception surfaces in whichever thread called it — which is likely a task-execution worker, so the task will fail. Any listener you write must handle its own errors.

---

## 6. Extension seams — where you *would* add an event spy

If Mill had a first-class listener API, the wire-up would live in these two files:

### 6a. Per-task boundary — `core/exec/src/mill/exec/Execution.scala:306-371`

```scala
val startTime = System.nanoTime() / 1000                           // 322  ← TASK START
val res = executeGroupCached(terminal, group, results, ...)        // 324
val endTime = System.nanoTime() / 1000                             // 352  ← TASK FINISH
val duration = endTime - startTime
profileLogger.log(terminal.toString, duration,
                  res.cacheStatus.profileValue,
                  res.valueHashChanged, deps.map(_.toString),
                  res.inputsHash, res.previousInputsHash)           // 359
```

Available at the seam: `terminal: Task[?]` (name via `.toString`; segments via `Task.Named#ctx.segments`), `deps: Seq[Task[?]]`, `logger`, `startTime`/`endTime`/`duration`, `res.cacheStatus`, `res.newResults(terminal)` (the `ExecResult`).

Missing at this seam: module path (must be recovered from the task), input/output *values* (only in nested results), exception (only if you also inspect `ExecutionResults` post-hoc — the exception path in `res` is available via `ExecResult.Exception`).

### 6b. Build boundary — `core/exec/src/mill/exec/Execution.scala:143-158`

```scala
def executeTasks(goals, reporter, testReporter, logger): Execution.Results =
  logger.prompt.withPromptUnpaused {
    os.makeDir.all(outPath)
    executionNestingDepth.incrementAndGet()
    try {
      PathRef.validatedPaths.withValue(...) {
        execute0(goals, logger, reporter, testReporter)             // ← ENTIRE BUILD
      }
    } finally executionNestingDepth.decrementAndGet()
  }
```

Available: `goals: Seq[Task[?]]`, `logger`, the returned `Execution.Results`.

### 6c. Public API wrapper — `core/eval/src/mill/eval/EvaluatorImpl.scala:328-375`

The last stable seam a user can hit without patching. `Evaluator.execute` is documented public API. A `WrappedEvaluator` that overrides `execute` can:
- swap `logger`, `testReporter`, `reporter` for its own,
- emit build-started / build-finished around the delegate call,
- walk `ExecutionResults.transitiveResults` post-execution to emit per-task summaries.

This gets you build-boundary and post-hoc events without touching Mill's internals, at the cost of losing real-time per-task callbacks.

---

## 7. API stability

- `mill.api.Evaluator`, `mill.api.ExecutionResults`, `mill.api.Logger`, `mill.api.TaskCtx`, `mill.api.Task` — public and stable (Mill 1.x).
- `mill.exec.Execution`, `mill.exec.GroupExecution`, `mill.internal.JsonArrayLogger`, `mill.internal.PromptLogger` — **internal**. Not in `mill.api.*`. Anything built on them will break across Mill versions.

Any first-class spy design either (a) sticks to `mill.api.*` and accepts the "build-boundary + post-hoc" limitation, or (b) lives in Mill core and gets versioned with the engine.

---

## 8. Rough mapping

| Maven / Gradle / Bazel | Mill equivalent (today) |
|---|---|
| `EventSpy` / `BuildService+OperationCompletionListener` / `@Subscribe` | *none* — closest is a wrapped `Logger` or the `TestReporter` |
| `.mvn/extensions.xml` / `init.gradle` / compile-time `BlazeModule` list | *none* — code in `build.mill` only |
| `SessionStarted` / `settingsEvaluated` / `CommandStartEvent` | *none* |
| `MojoStarted` / `TaskExecutionListener.beforeExecute` / `ActionStartedEvent` | *no callback* — data exists at `Execution.scala:322` but there is no interface to receive it |
| `MojoSucceeded/Failed` / `TaskFinishEvent` / `ActionExecutedEvent` | `ExecutionResults.transitiveResults(task)` post-hoc; BSP notifications for compile/test only |
| `MavenExecutionResult` / `BuildResult` (Flow API) / `BuildCompleteEvent` | `Evaluator.Result` returned from `execute` |
| Build Event Protocol / Tooling API `ProgressListener` | BSP (compile + test only) |
| `RepositoryEvent` / dependency-download events | *none* — Coursier emits logs, not events |

The gap the user is trying to fill is real: today, adding per-module telemetry to a Mill build requires either wrapping `Evaluator.execute` in every `build.mill` (invasive per-repo change) or patching the Mill engine and shipping a fork.
