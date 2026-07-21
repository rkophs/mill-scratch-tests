# Build Event Spies: A Comparative Literature Review

**Motivation.** We run several thousand Java repositories through an internal CI. Today, each build is Maven, and our CI ingests build events via a Maven `EventSpy` to produce per-module reports, per-module logs and UIs, and a telemetry stream we use for build-optimization signals across the fleet. We are migrating those repositories to **Mill**. The blocker: Mill has no first-class equivalent of `EventSpy`, and the migration cannot land without one.

This document compares how Maven, Bazel, Gradle, and Mill each expose "the build is doing X" to out-of-tree observers, along the four axes we care about:

1. **How is a spy implemented** — what interface(s) do you write against?
2. **How is a spy registered** — script? DI/service-loader? CLI flag? External protocol? Recompile the binary?
3. **Sync vs async and threading** — will the runtime call you on the build's hot path? Are you responsible for concurrency?
4. **What state does an event carry** — task/module identity, timestamps, cache status, error details, byte counts, etc.?

Then it closes with a concrete design recommendation for adding an event-spy surface to Mill.

Detailed per-tool references live in the companion docs: [`maven-events.md`](./maven-events.md), [`bazel-events.md`](./bazel-events.md), [`gradle-events.md`](./gradle-events.md), [`mill-events.md`](./mill-events.md). This document assumes the reader has skimmed those and focuses on the cross-cutting comparison.

---

## 1. Executive summary

|  | **Maven** | **Bazel** | **Gradle** | **Mill (today)** |
|---|---|---|---|---|
| **First-class listener API?** | Yes: `EventSpy` | Yes: `BlazeModule` + Guava `EventBus` | Yes: `BuildEventsListenerRegistry` + `FlowScope` (+ legacy `BuildListener`) | **No** |
| **User-space registration (no fork)?** | Yes — jar + `.mvn/extensions.xml` | **No** — `BlazeModule`s are baked into the binary at compile time | Yes — plugin + `apply`, or init script | **No** — must wrap `Evaluator.execute` in `build.mill` per repo |
| **External-process event stream?** | No shipped wire protocol; achievable via embedder (`maven-embedder` + `ExecutionListener`) or in-process `EventSpy` writing to a sidecar. | **Yes** — Build Event Protocol (`--bes_backend`, `--build_event_json_file`) | Yes — Tooling API `ProgressListener` (how IntelliJ, Buildship, Android Studio drive Gradle) | Partial — BSP, but only compile & test |
| **Task-boundary events?** | Yes — `MojoStarted/Succeeded/Failed` | Yes — `ActionStartedEvent` / `ActionExecutedEvent` / `TargetCompleteEvent` | Yes — `TaskFinishEvent` (via `OperationCompletionListener`) | **No callback**; per-task data is written to `out/mill-profile.json` and returned in `ExecutionResults` post-hoc |
| **Concurrency model** | Sync, on firing thread; parallel under `-T` | Sync per-subscriber, many threads; `@AllowConcurrentEvents` opt-in | Modern API is on a `BuildService` (isolated, thread-safe by design) | Sync, on task worker thread |
| **Errors thrown by the spy** | Caught + logged by `EventSpyDispatcher` | Depends on subscriber; EventBus swallows unless you handle | Depends on interface; modern paths are isolated | **Uncaught** — kills the calling task |
| **Timestamps in events?** | No — spy captures wallclock itself | Some events carry them; BEP is timestamped | Tooling API events have start/end times; `TaskFinishEvent` carries duration | Chrome profile has μs timestamps; `mill-profile.json` has ms duration |

The pattern is clear: **Maven has the friendliest user-space extension model, Gradle has the friendliest modern in-process API, Bazel has the friendliest external-process story via BEP, and Mill has the least support of any of them.**

> **A note on "external-process event stream."** Bazel and Gradle both ship wire protocols — defined message schemas plus a transport — that let a *separate* process (an IDE, a CI runner) receive events from a build. Maven ships neither a schema nor a transport, but ships something arguably more general: `EventSpy` runs inside `mvn` and can forward events over any transport the implementer wants (socket, gRPC, log file, kafka). That's how a lot of enterprise Maven CI systems get events out today. Meanwhile the `maven-embedder` API lets another JVM run Maven in-process and attach an `ExecutionListener`, giving Tooling-API-equivalent semantics without the daemon boundary — that's how m2e (Eclipse) works. The difference between "shipped wire protocol" and "shipped in-process API you can wrap in your own transport" is real, but it doesn't map cleanly to yes/no.

---

## 2. Axis 1 — How the spy is implemented

### Maven — one interface, three methods

```java
public interface EventSpy {
    void init(Context ctx);
    void onEvent(Object event);   // firehose
    void close();
}
```

`onEvent` is a firehose across everything: `ExecutionEvent` (17 lifecycle kinds), `RepositoryEvent`, `SettingsBuilderRequest/Result`, `ToolchainsBuilderRequest/Result`, `MavenExecutionRequest/Result`, `DependencyResolutionRequest/Result`. One implementation covers the whole build.

### Bazel — extend a class *and* subscribe to an event bus

Bazel splits the surface. You always start with a `BlazeModule` (~40 overridable lifecycle methods — `beforeCommand`, `afterAnalysis`, `afterCommand`, `blazeShutdown`, ...). Then, from `beforeCommand(env)`, you register on a Guava `EventBus`:

```java
@Override public void beforeCommand(CommandEnvironment env) {
    env.getEventBus().register(this);
}
@Subscribe @AllowConcurrentEvents
public void onAction(ActionExecutedEvent e) { ... }
```

There are ~130 event classes on the internal bus (see the bazel doc §4). Extremely fine-grained; you subscribe to specific classes rather than a firehose.

### Gradle — layered, with a modern vs legacy split

Two generations of API:

- **Legacy interfaces** (deprecated under the configuration cache): `BuildListener`, `TaskExecutionListener`, `ProjectEvaluationListener`, `TaskExecutionGraphListener`, `DependencyResolutionListener`, `StandardOutputListener`. Still callable but discouraged.
- **Modern, config-cache-safe interfaces:**
  - `OperationCompletionListener` on a `BuildService` — per-task completion.
  - `FlowAction<P>` via `FlowScope.always(...)` — build-completion side effects.
  - `GradleLifecycle.beforeProject/afterProject` with `IsolatedAction<Project>` — replaces `beforeProject { }` closures.

### Mill — no dedicated interface; you have to synthesize one

The closest existing hooks are:

- `mill.api.Logger` — you can wrap it and intercept `info/warn/error/ticker/debug` calls. But it carries **only free-form strings**, no task identity, no cache status, no result.
- `mill.api.daemon.internal.TestReporter` — per-test events (from `sbt.testing.Event`), for **tests only**.
- `mill.api.daemon.internal.CompileProblemReporter` — per-file compiler problems, for **compilation only**.
- `mill.api.ExecutionResults` — a *post-hoc* map of `Task[?] -> ExecResult[Val]`. Rich (all outcomes, all exceptions, cache-uncached breakdown), but only available after the build finishes.
- BSP — external protocol, but again only compile + test.

There is no single interface a Mill user can implement to receive the union of these events during a build.

---

## 3. Axis 2 — How the spy is registered (this is the critical one)

**Registration mechanism drives whether a spy is a shared team artifact (Maven, Gradle) or a bespoke per-repo hack (Mill today).**

### Maven — DI on the core-extensions classloader

1. Write a class annotated `@Named @Singleton` implementing `EventSpy`.
2. Package it as a jar. Add `sisu-maven-plugin` with the `main-index` goal to generate `META-INF/maven/org.apache.maven.api.di.Inject`.
3. Install it via one of:
   - `.mvn/extensions.xml` at project root — Maven resolves the artifact and creates an isolated `ClassRealm`.
   - `~/.m2/extensions.xml` — user-wide.
   - `$MAVEN_HOME/conf/extensions.xml` — installation-wide (this is our CI vector today).
   - `-Dmaven.ext.class.path=/path/to/ext.jar` — CLI-scoped.

The dispatcher (`EventSpyDispatcher`) is `@Named @Singleton` with a `List<EventSpy>` constructor. Sisu collects every implementation on the classpath and injects them — zero user code required to activate.

> Corrected from the earlier misconception: **`EventSpy` is not a mojo and is not registered from a `<profile>`.** Mojos are `@Mojo`-annotated plugin goals; `EventSpy` is a DI component discovered through the core-extensions mechanism. See [`maven-events.md` §3](./maven-events.md).

### Bazel — compile-time only

Every `BlazeModule` is enumerated in the argument list of `BlazeRuntime.main(...)`. There is no `ServiceLoader`, no discovery. To ship a spy you must either fork Bazel or produce a custom launcher `java_binary` that lists your module.

The only user-space registration path is **the Build Event Protocol** — turn on `--build_event_json_file=/path` (or `--bes_backend=grpc://...`) and consume the stream out-of-process. That's how BuildBuddy, EngFlow, ResultStore, and Bazel's own IDE integrations plug in — nobody uses in-process `BlazeModule` registration for tenant code.

### Gradle — many paths, ordered by "how early can I hook"

1. **Init scripts** (`~/.gradle/init.d/*.gradle`, `-I <script>`, packaged in a custom Gradle distribution) — the earliest hook; catches `beforeSettings`.
2. **Settings scripts** (`settings.gradle`) — post-init.
3. **Build scripts** (`build.gradle`) — after project configuration begins; too late for settings hooks.
4. **`Plugin<Settings>` / `Plugin<Project>` / `Plugin<Gradle>`** — apply from the corresponding script.
5. **Auto-applied plugins** via `AutoAppliedPluginRegistry` — Gradle discovers them without any `apply` call. Develocity uses this to inject itself when `--scan` or `--develocity-url` is present.
6. **Tooling API `ProgressListener`** — out-of-process, from a client that launched the build.
7. **`BuildEventsListenerRegistry.onTaskCompletion(Provider<BuildService>)`** — the recommended in-process path for per-task hooks.
8. **`FlowScope.always(FlowAction, ...)`** — the recommended path for build-completion side effects.

For a shared enterprise spy the analog to Maven's `~/.m2/extensions.xml` is either **the init-script-in-distribution pattern** or the **`AutoAppliedPluginRegistry` pattern** — both let you activate a spy without every repo opting in.

### Mill — nothing to register against

You cannot register a listener. Every observation surface (`Logger`, `TestReporter`, `CompileProblemReporter`) is a **parameter to `Evaluator.execute(...)`**, meaning the only way to inject one is to be the code that calls the evaluator. Users don't call the evaluator; the Mill CLI does. So a spy in Mill today means one of:

- **Wrap `Evaluator.execute` in `build.mill`** — must be duplicated in every repository.
- **BSP client** — only sees compile + test.
- **Post-hoc: parse `out/mill-profile.json` and `out/mill-chrome-profile.json`** — not real-time.
- **Patch the Mill engine and ship a fork.**

There is no `.mill/extensions.xml`, no `META-INF/services` discovery, no CLI flag to inject a listener class, and no plugin system that fires on task boundaries.

---

## 4. Axis 3 — Sync vs async and threading

|  | Dispatch | Thread the listener runs on | Concurrency guarantees | If the listener throws |
|---|---|---|---|---|
| **Maven `EventSpy`** | Sync `for` loop in `EventSpyDispatcher.onEvent` | The thread firing the event — may be a `-T` worker | None — implementer must be thread-safe | Caught + logged; build continues |
| **Maven `ExecutionListener`** | Sync direct call from `DefaultExecutionEventCatapult.fire` | Same | Same | Propagates; can fail the build |
| **Bazel Guava `EventBus`** | Sync per subscriber; the bus is single-thread by default | Whatever thread posted the event | `@AllowConcurrentEvents` opt-in for thread-safe subscribers | Bus logs it; other subscribers still run |
| **Bazel `BlazeModule` lifecycle** | Sync direct call from `BlazeRuntime` / `BlazeCommandDispatcher` | Main command thread | Serial | Propagates |
| **Gradle legacy `TaskExecutionListener`** | Sync | Whatever thread ran the task | None | Propagates; can fail the build |
| **Gradle `OperationCompletionListener` on `BuildService`** | Sync per event | Delivered on a Gradle internal thread pool | Gradle guarantees isolation & thread safety of the BuildService | Isolated; Gradle reports it |
| **Gradle `FlowAction`** | Sync, at end of build | Post-build | N/A (once) | Reported at build end |
| **Mill custom `Logger` / `TestReporter`** | Sync | Task worker thread | None — Mill runs tasks in parallel by default (`-j`) | **Uncaught** — surfaces in the calling task; task fails |
| **Mill `ExecutionResults` (post-hoc)** | Post-return | Whichever thread called `Evaluator.execute` | Single-threaded consumption | N/A |

Two things worth noting for the Mill design:

- **Every peer tool wraps dispatch in try/catch** so a broken spy can't take down the build. Mill's existing surfaces do not — a new spy API should.
- **Every peer tool has non-trivial thread semantics.** Gradle chose to constrain them (BuildService isolation); Maven and Bazel documented them (thread-safe your listener). Mill should decide up front — I'd lean Gradle-style isolation because Mill's parallelism is more aggressive than Maven's default and less obvious than Bazel's action-context model.

---

## 5. Axis 4 — What each event carries

The dimension we most care about for CI reporting.

### Task/module identity

| Tool | Available |
|---|---|
| Maven | `MavenSession`, `MavenProject`, `MojoExecution` (plugin GAV, mojo name, goal, phase) |
| Bazel | `Label`, `ConfiguredTarget`, `Action` (mnemonic, owner label, primary output); config transitions available |
| Gradle | `Task.getPath()`, `TaskFinishEvent.getDescriptor()`, project path |
| Mill | Post-hoc: `Task[?]` object; `Task.Named#ctx.segments` gives fully-qualified name. Not present on any real-time interface. |

### Timestamps

| Tool | Available |
|---|---|
| Maven | Not on the event — listener must capture wallclock at start/end |
| Bazel | On many `Action*Event`s (nanos) and on the entire BEP wire stream |
| Gradle | `OperationDescriptor.getStartTime/getEndTime` on Tooling API events; `TaskFinishEvent` has duration |
| Mill | Chrome trace: μs precision, thread ID. `mill-profile.json`: ms per task. Not present on `Logger` or `TestReporter` interfaces. |

### Cache / incrementality signal

| Tool | Available |
|---|---|
| Maven | No (no per-mojo cache in stock Maven) |
| Bazel | `CachedActionEvent`, remote-cache upload events, action-change-pruned events |
| Gradle | `TaskFinishEvent` result exposes `TaskSuccessResult.isFromCache/isUpToDate/isIncremental` |
| Mill | `mill-profile.json` has `cached`, `valueHashChanged`, `inputsHash`, `previousInputsHash` — but only post-hoc |

### Error / exception details

| Tool | Available |
|---|---|
| Maven | `ExecutionEvent.getException()` on `*Failed`; `MavenExecutionResult.getExceptions()` aggregated |
| Bazel | `ActionExecutedEvent` has exception + stdout/stderr paths; BEP `Aborted` carries `AbortReason` |
| Gradle | `TaskFinishEvent` result exposes failures with cause chain |
| Mill | `ExecResult.Exception(throwable, OuterStack)` in `ExecutionResults.transitiveResults` — post-hoc only |

### Byte transfers (dependency downloads)

| Tool | Available |
|---|---|
| Maven | `TransferEvent.getTransferredBytes()`, plus resource + repo |
| Bazel | `DownloadProgressEvent`, `DownloadCacheHitEvent`, `RegistryFileDownloadEvent`, `FetchEvent` |
| Gradle | `Configuration.getIncoming().afterResolve { ... }` gives resolution results but not per-byte progress in modern APIs |
| Mill | Not exposed; Coursier emits its own logs |

### Aggregated result

| Tool | Available |
|---|---|
| Maven | `MavenExecutionResult` with per-project `BuildSummary` |
| Bazel | `BuildCompleteEvent` with `BuildResult` + `DetailedExitCode`; BEP `BuildFinished` |
| Gradle | `FlowProviders.getBuildWorkResult()` for `FlowAction`; `TaskExecutionGraph`; `BuildResult` on legacy path |
| Mill | `Evaluator.Result` / `ExecutionResults` — very rich |

**Where Mill is strongest** (paradoxically) is the *post-hoc* view: `ExecutionResults` gives every task's success/failure, cause, cache metadata, and dependency structure in one map. Every peer tool exposes similar data in dribs and drabs *during* the build; Mill exposes almost none of it during the build but exposes all of it after.

---

## 6. What actually matters for our CI

Recap of the concrete requirements:

1. **Per-module reports and per-module logs.** We need to know, for each module (project/build target/task-group), when it started, when it finished, whether it passed, why it failed if not, and which log lines belong to it.
2. **Real-time-ish telemetry.** Not necessarily millisecond-latency, but per-task events flushed within seconds so CI can annotate the UI as the build progresses.
3. **Fleet-wide registration with zero per-repo code.** Thousands of repositories. Repos declare their build in **`build.mill.yaml` only** — no `build.mill` scripting, no bootstrap-module override, no imperative Scala. The single vehicle we have is a shared jar that every repo already pulls in via:
   ```yaml
   mill-build:
     mvnDeps:
       - com.myorg:myorg-mill:1.2.3
   ```
   The spy must ride in on that jar (or on another out-of-repo channel like a JVM/env config). "Add a line to each `build.mill`" is not an option.
4. **Doesn't kill the build.** A spy fault must be logged, not crash the task.

Mapping requirements to what each tool offers:

| Requirement | Maven | Bazel | Gradle | Mill (today) |
|---|---|---|---|---|
| Per-module identity | ✓ `MavenProject` | ✓ `Label` | ✓ project path | ⚠ post-hoc only |
| Per-task/mojo events | ✓ `MojoStarted/Succeeded` | ✓ `ActionExecutedEvent` | ✓ `TaskFinishEvent` | ✗ |
| Real-time flush | ✓ | ✓ (in-proc) / BEP is real-time | ✓ | ✗ (mill-profile is per-task, but Logger is the only sync surface — and it has no metadata) |
| Fleet-wide install without per-repo change | ✓ (`~/.m2/extensions.xml` or installation `conf/`) | ✗ (must ship custom bazel) — usable via `--bes_backend` in the runner wrapper | ✓ (custom distribution with init.d, or auto-applied plugin) | ✗ (must edit every `build.mill`) |
| Fault isolation | ✓ (caught + logged) | Partial (bus swallows) | ✓ (BuildService isolation) | ✗ (throws through task) |

Mill fails three of the five requirements. The bottom row is why every other tool has a story here and Mill does not.

---

## 7. Recommendation — introduce a `BuildListener` extension surface to Mill

The right shape for Mill borrows from three places:

- **Maven's registration model** — DI-style discovery via a service file, activated via a global config so we don't need to touch every `build.mill`.
- **Gradle's `BuildService` isolation** — the listener is instantiated by Mill, gets its own thread-safety guarantee, and doesn't crash the build if it throws.
- **Mill's own idioms** — Scala trait, `ExecResult` sum type, `Task[?]` handle, `TaskCtx.log` access.

### 7.1 Public interface

Add to `mill.api` (the stable API surface):

```scala
package mill.api

trait BuildListener {
  def buildStarted(ctx: BuildListener.BuildCtx): Unit = ()
  def buildFinished(result: ExecutionResults, wallMillis: Long): Unit = ()

  def taskStarted(task: Task[?], startedAtEpochMs: Long): Unit = ()
  def taskFinished(
      task: Task[?],
      result: ExecResult[?],
      durationMs: Long,
      cacheStatus: CacheStatus,
      inputsHash: Int
  ): Unit = ()

  def onLog(task: Option[Task[?]], level: LogLevel, message: String): Unit = ()
}

object BuildListener {
  trait BuildCtx {
    def workspace: os.Path
    def goals: Seq[Task[?]]
    def jobs: Int
    def rootModule: mill.api.Module
  }
}
```

Rationale for the shape:

- **Default no-op methods** — matches `AbstractEventSpy` and `AbstractExecutionListener`. Implementers only override what they need.
- **`Task[?]` instead of a stringly-typed name** — lets the listener recover module path via `task.ctx.segments` and enclosing module. String labels can be derived; the reverse is lossy.
- **`ExecResult[?]`, not a fresh Mill-specific enum** — reuses the existing `Success/Skipped/Aborted/Failure/Exception` sum type. Implementers can pattern-match; `ExecResult.Exception` already gives them `Throwable` + `OuterStack`.
- **`durationMs` computed by Mill, not the listener** — Maven's decision to force listeners to compute their own timing was a mistake; every spy re-implements it. Mill can just measure once inside the engine.
- **`inputsHash` + `cacheStatus` in `taskFinished`** — this is the data our fleet-wide optimizer wants for identifying frequently-recomputed-but-shouldn't-be tasks. Already computed by Mill (`Execution.scala:359`), just not exposed.
- **`onLog` with an `Option[Task[?]]`** — lets the listener attribute log lines to the currently-running task. Necessary for the per-module log UI. `None` for build-scope logs before/after task execution.

### 7.2 Registration mechanism

Given the constraint in §6.3 (YAML-only, no per-repo Scala, shared `myorg-mill` jar is the vehicle), the primary registration mechanism must ride on **the meta-build classpath**.

**Primary: JVM `ServiceLoader` on the meta-build classloader.**

Ship `META-INF/services/mill.api.BuildListener` inside `myorg-mill-1.2.3.jar`, listing the FQCNs of implementations. At `Evaluator` construction time, Mill does:

```scala
val listeners: List[BuildListener] =
  ServiceLoader.load(classOf[BuildListener], metaBuildClassLoader)
               .asScala.toList
```

The `metaBuildClassLoader` is the `MillURLClassLoader` created at `runner/daemon/src/mill/daemon/MillBuildBootstrap.scala:540-546` from `runClasspath` (the resolved `mill-build.mvnDeps`). It's a plain `URLClassLoader`, retained in `RunnerSharedState.Frame.Reusable` through task execution, with child-first delegation for resources (`META-INF/services` is not in the shared-prefix filter at line 545) — so ServiceLoader finds jar-local providers without shadowing by the launcher classpath.

**Consumer-repo cost: zero.** Their `build.mill.yaml` already declares the dep. Dropping the jar is the registration.

**Secondary paths (opt-in, for other consumers):**

1. **`MILL_LISTENER_CLASSPATH=/opt/mill-listeners.jar[:...]` env var.** For deployments where the listener must live outside the meta-build (e.g., a Mill launcher wrapper on a CI image that adds listeners regardless of the repo's YAML). Mill also does `ServiceLoader.load` against a classloader built from this classpath.
2. **CLI flag `--listener-classpath=...`.** Same discovery, one-off activation, useful for local debugging.
3. **Programmatic `Evaluator.addListener(...)` from imperative build code.** Additive — preserves the option for repos that *do* have a `build.mill` and want to add their own listener. Not the primary path.

**Explicitly rejected:**
- Requiring `import $ivy` in `build.mill` — no `build.mill` to edit.
- Requiring an override on the RootModule — the constraint says no bootstrap override.
- Requiring a YAML key like `mill-build.listeners:` — could work as a nicety, but is redundant with ServiceLoader-on-classpath and adds parsing surface. Only add it if the meta-build classpath approach has an operational reason it can't be the default.

### 7.3 Dispatch semantics

- **Synchronous dispatch on the task-firing thread.** Matches Maven and Bazel; simpler than a queue. If a listener is slow, that's the listener's problem to solve (async internally). Document this.
- **Wrap every callback in try/catch inside Mill's dispatcher.** Never propagate a listener exception. Log at WARN with the listener class name. Maven's `EventSpyDispatcher` is the reference (`EventSpyDispatcher.onEvent` lines 78–89).
- **Ordering.** Iterate `ServiceLoader` results in a stable order; document that ordering is deterministic within a JVM but not user-controllable. Same trade-off Maven makes.
- **Thread safety.** Document that listeners **must** be thread-safe — Mill's `-j` parallelism means `taskStarted` / `taskFinished` / `onLog` will be called concurrently from worker threads. Consider following Gradle's lead and providing a `SerializedBuildListener` wrapper that funnels calls through a single background thread, for listener authors who want simplicity over throughput.

### 7.4 Where in the Mill engine

Two files to edit (see [`mill-events.md` §6](./mill-events.md)):

- `core/exec/src/mill/exec/Execution.scala:143-158` (`executeTasks`) — dispatch `buildStarted` before `execute0` and `buildFinished` after.
- `core/exec/src/mill/exec/Execution.scala:322-359` (per-task boundary) — dispatch `taskStarted` after `startTime` capture and `taskFinished` after the `profileLogger.log(...)` call.

Log routing (`onLog`) integrates in `PrefixLogger` or `PromptLogger`. `PromptLogger`'s existing `logLock` synchronization gives us the ordering guarantee for free.

### 7.5 Migration path

Given that this requires an engine change *and* the YAML/no-scripting constraint rules out most workarounds:

1. **Phase 0 — external post-hoc parser.** With today's stock Mill, the only zero-repo-change data source is `out/mill-profile.json` and `out/mill-chrome-profile.json`, written after each build. A CI-side parser can get per-task duration, cache status, inputs hash, and (from chrome trace) per-thread timing. Not real-time, no error details beyond exit code. Useful only as a bridge — it gives fleet-wide visibility while Phase 1 lands, but does not replicate the current EventSpy telemetry.
2. **Phase 1 — patched Mill, shipped via the CI runner.** Fork Mill with:
   - `mill.api.BuildListener` in the stable API surface (§7.1).
   - `ServiceLoader.load(BuildListener.class, metaBuildClassLoader)` at Evaluator construction (§7.2).
   - Dispatch wired into `Execution.scala:143-158` (build boundary) and `Execution.scala:322-359` (task boundary).
   - Try/catch wrapping every dispatch (§7.3).

   Ship the patched Mill as our runner's default `mill` binary and put `META-INF/services/mill.api.BuildListener` inside the `myorg-mill` jar the repos already consume. **Zero repo-side changes** — the existing YAML + shared-jar setup is sufficient.
3. **Phase 2 — upstream.** Open a Mill RFC with this design. The maintainers are receptive to observability features (BSP support, chrome tracing, mill-profile.json all landed) and this fills an obvious gap. Until upstream, we carry a small patch against Mill main; the surface is contained (two files in `core/exec`, one new file in `core/api`, one Evaluator initialization call site).

### 7.6 Non-goals for the first cut

- **Not a wire protocol.** No BEP-style out-of-process stream in v1. In-process listeners cover our CI use case (CI already runs in the same JVM as Mill). BEP-equivalent can come later if IDE integrations demand it.
- **Not per-byte transfer events.** Coursier telemetry can come through its own channel; keep the initial interface small.
- **Not settings/toolchains events.** Mill has no equivalent phases; nothing to expose.

---

## 8. Appendix — one-liner takeaways

- **Maven's model is what we're trying to replicate.** DI-discovered spy, no per-repo change, fault-isolated, forwards every category of event through one method.
- **Bazel is the anti-example.** Powerful in-process API, but you must fork the binary to use it, so real users go through BEP instead.
- **Gradle is the modernization roadmap.** Started with sync in-process listeners (like Maven), migrated to isolated BuildServices, added an out-of-process story via Tooling API. Mill can leapfrog most of the legacy.
- **Mill has the raw data.** `ExecutionResults` is already richer than most peers' post-hoc data. What's missing is a real-time seam and a registration mechanism — both of which are small, well-scoped code changes.
