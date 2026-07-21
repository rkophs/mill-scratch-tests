# Bazel Event Hooks

How to react to things that happen during a Bazel build: what events are exposed, which interfaces implement each one, and — critically — *where* you can plug an implementation into the runtime.

Source references point at the Bazel source tree (`bazelbuild/bazel` on GitHub, cloned locally at `~/code/bazel`).

---

## 1. What kinds of events can be captured

| Category | Examples |
|---|---|
| **Server lifecycle** | Bazel server startup / shutdown / crash |
| **Command lifecycle** | before / after each `bazel` command (build, test, query, clean, …) |
| **Workspace init** | first-time workspace setup, Skyframe function registration |
| **Loading phase** | target pattern parsing, package loading, loading failures |
| **Analysis phase** | analysis started / completed, target configured, target completed, analysis failure, configuration transitions |
| **Execution phase** | execution started / finished, per-action started / completed / cached, spawn scheduling / running / cached |
| **Repository / fetch** | external repo resolved / failed, download progress, cache hits, bzlmod registry downloads |
| **Test lifecycle** | test filtering, per-test attempts, test summary |
| **Metrics / system** | build metrics event, memory pressure, CPU/disk/thermal advisories |
| **Logging / output** | INFO / WARNING / ERROR / PROGRESS / STDOUT / STDERR events flowing through the `Reporter` |
| **Wire-level (external)** | the full Build Event Protocol stream — `BuildStarted`, `TargetComplete`, `ActionExecuted`, `TestResult`, `BuildFinished`, … |

Unlike Gradle, there is **no user-visible split** between "classic" and "modern" listeners — the mechanism has been stable. What varies is *which channel* you use: in-process pub/sub, lifecycle hooks, or the wire-level BEP.

---

## 2. The interfaces you implement

### `BlazeModule` — the primary plugin API

`src/main/java/com/google/devtools/build/lib/runtime/BlazeModule.java` — abstract class with ~40 overridable methods, all with empty defaults. Extend and override what you need.

Grouped by phase:

| Group | Methods |
|---|---|
| **Server startup** | `getStartupOptions`, `globalInit`, `getFileSystem`, `blazeStartup`, `serverInit(ServerBuilder)`, `initializeRuleClasses(ConfiguredRuleClassProvider.Builder)`, `blazeShutdown`, `blazeShutdownOnCrash` |
| **Workspace init** | `workspaceInit(runtime, directories, WorkspaceBuilder)` |
| **Command lifecycle** | `getCommonCommandOptions`, `getCommandOptions(name)`, **`beforeCommand(CommandEnvironment)`**, `getOutputListener`, `getOutputService`, `afterCommand`, `commandComplete` |
| **Analysis** | `afterAnalysis(env, request, buildOptions, AnalysisResult)`, `afterTopLevelTargetAnalysis`, `afterSingleAspectAnalysis`, `afterSingleTestAnalysis`, `coverageArtifactsKnown` |
| **Execution** | `executorInit(env, request, ExecutorBuilder)`, `registerActionContexts(...)`, `registerSpawnStrategies(...)` |
| **Package loading** | `getPackageSettings`, `getPackageValidator`, `getPackageLoadingListener`, `getPackageOverheadEstimator` |
| **Miscellaneous** | `getQueryRuntimeHelperFactory`, `getCoverageReportFactory`, `createProjectFileProvider`, `getPrecomputedValues`, `postsBuildMetricsEvent` |

### The pub/sub side: Guava `EventBus` with `@Subscribe`

There is no dedicated `BuildListener` / `TaskExecutionListener` interface family like Gradle's. Instead you subscribe to individual event classes on the Guava `EventBus`.

```java
@Subscribe @AllowConcurrentEvents
public void onActionExecuted(ActionExecutedEvent event) { ... }
```

`register(this)` on the bus is the only ceremony. See section 4 for the event catalog.

### The reporting side: `EventHandler` / `ExtendedEventHandler` / `Reporter`

For console-style INFO / WARNING / ERROR events:

| Type | Location | Purpose |
|---|---|---|
| `EventHandler` | `lib/events/EventHandler.java` | `void handle(Event event)` |
| `ExtendedEventHandler` | `lib/events/ExtendedEventHandler.java` | adds `void post(Postable)` + `cleanup()` |
| `Reporter` | `lib/events/Reporter.java` | fans out to a queue of handlers |
| `Event` | `lib/events/Event.java` | immutable; `Event.info(...)`, `Event.warn(...)`, `Event.error(...)` |
| `EventKind` | `lib/events/EventKind.java` | `FATAL, ERROR, WARNING, INFO, PROGRESS, DEBUG, START, FINISH, SUBCOMMAND, STDOUT, STDERR, PASS, FAIL, TIMEOUT, CANCELLED, DEPCHECKER` |

### The out-of-process side: `BuildEvent` + `BuildEventTransport`

If you're shipping events to another process:

| Type | Location | Purpose |
|---|---|---|
| `BuildEvent` | `lib/buildeventstream/BuildEvent.java` | internal events implement `asStreamProto(BuildEventContext)` to serialize to wire protobuf |
| `BuildEventTransport` | `lib/buildeventstream/BuildEventTransport.java` | pluggable sink — `sendBuildEvent()`, `close()`, `getBesUploadMode()`, … |
| Wire schema | `lib/buildeventstream/proto/build_event_stream.proto` | the protobuf definitions for the external stream |

---

## 3. Where can you register a listener?

**Short answer: there is one primary registration site — inside a `BlazeModule` — and it's compile-time wired into the Bazel binary itself.** There is no build-file equivalent to Gradle's init/settings/build scripts, and no `META-INF/services`-style discovery.

Here's the full menu.

### 3a. Compile a `BlazeModule` into the Bazel binary

The canonical way. Every default module — including the terminal UI, the profiler, remote execution, and BEP itself — is a `BlazeModule` wired into the `java_binary` that produces `bazel`.

```java
public class MyModule extends BlazeModule {
  @Override
  public void beforeCommand(CommandEnvironment env) {
    env.getEventBus().register(this);
    env.getReporter().handle(Event.info("MyModule active"));
  }

  @Subscribe @AllowConcurrentEvents
  public void onAction(ActionExecutedEvent e) { /* ... */ }

  @Subscribe
  public void onBuildComplete(BuildCompleteEvent e) { /* ... */ }
}
```

The registration itself happens in `BlazeRuntime.main(...)`:

```java
// BlazeRuntime.java:950
public static void main(
    Iterable<Class<? extends BlazeModule>> blazeModuleClasses,
    Iterable<BlazeService> blazeServices,
    String[] args, ...) {
  ImmutableList<BlazeModule> blazeModules = createBlazeModules(blazeModuleClasses);
  ...
}
```

`createBlazeModules` (`BlazeRuntime.java:988`) reflectively invokes the no-arg constructor of each class. There is no ServiceLoader / `META-INF/services` discovery — the list is *literally the argument to `main`*, baked in at build time.

To add your own module you have to produce a Bazel binary that lists your module in its class list. In practice: fork Bazel, or build a custom launcher `java_binary` that depends on the default modules plus yours.

Runtime iteration happens at every phase. Examples:

```java
// BlazeCommandDispatcher.java:492
for (BlazeModule module : runtime.getBlazeModules()) {
  module.beforeCommand(env);
}

// ExecutionTool.java:173
for (BlazeModule module : runtime.getBlazeModules()) {
  module.executorInit(env, request, executorBuilder);
  module.registerActionContexts(actionContextRegistryBuilder, env, request);
  module.registerSpawnStrategies(spawnStrategyRegistryBuilder, env);
}

// BlazeRuntime.java:810
for (BlazeModule module : blazeModules) {
  module.afterCommand();
}
```

### 3b. Subscribe to the `EventBus` from inside your module

Once your `BlazeModule` is in the runtime, `beforeCommand(env)` hands you a fresh Guava `EventBus` and `Reporter` per command:

```java
@Override
public void beforeCommand(CommandEnvironment env) {
  env.getEventBus().register(this);       // pub/sub
  env.getReporter().addHandler(myHandler); // logging / console events
}
```

`register(this)` scans your class for `@Subscribe` methods and wires them up. Use `@AllowConcurrentEvents` when your handler is thread-safe — action / spawn events fire from many threads.

### 3c. Consume the Build Event Protocol from outside the process

The only registration path that does **not** require compiling Java into the Bazel binary. Turn on any of these flags on `bazel build` (or `test`, `run`, …):

- `--build_event_text_file=<path>` — human-readable protobuf text
- `--build_event_binary_file=<path>` — length-delimited binary protobuf
- `--build_event_json_file=<path>` — JSON stream
- `--bes_backend=grpc://host:port` — push to a gRPC Build Event Service

Flag definitions: `lib/buildeventstream/transports/BuildEventStreamOptions.java`.

An external consumer reads the file (or serves the gRPC endpoint) and interprets the `BuildEventStreamProtos.BuildEvent` messages defined in `build_event_stream.proto`. This is how CI dashboards, ResultStore, BuildBuddy, EngFlow, and Bazel's own IDE integrations get their event streams.

Internally, the wiring is still a `BlazeModule` — `BuildEventServiceModule` at `lib/buildeventservice/BuildEventServiceModule.java`. Its `beforeCommand` (line ~350) reads the flags, instantiates transports (`createBepTransports` at line ~839), builds a `BuildEventStreamer`, and calls `cmdEnv.getEventBus().register(streamer)`. The streamer has `@Subscribe` methods that translate every internal event into the wire-level `BuildEvent` and forward it to every configured transport.

### 3d. A custom `BuildEventTransport` (rare)

If the built-in file / gRPC transports aren't enough (e.g. you want to stream events into Kafka or a custom database), implement `BuildEventTransport`:

```java
String name();
void sendBuildEvent(BuildEvent event);      // non-blocking enqueue
ListenableFuture<Void> close();             // graceful shutdown
ListenableFuture<Void> getHalfCloseFuture();
Duration getTimeout();
boolean mayBeSlow();
BesUploadMode getBesUploadMode();           // WAIT_FOR_UPLOAD_COMPLETE | NOWAIT | FULLY_ASYNC
BuildEventArtifactUploader getUploader();
String getInvocationId();
```

But there's no runtime discovery of transports either — you still need a `BlazeModule` that instantiates yours, which means you're back to compiling into the binary.

### 3e. `--workspace_status_command` — the tiny script hook

The one out-of-tree, no-Java hook: a shell script that runs once per build and prints key-value pairs. Wired into the wire schema as a `WorkspaceStatus` BEP event and available to `genrule` etc. as stamp variables. Not a general event mechanism, but the lightweight "run something on every build" escape hatch.

### 3f. What's *not* available

- **No init.gradle equivalent.** No user-writable file that Bazel reads at startup to install listeners.
- **No `META-INF/services` / ServiceLoader.** Modules are enumerated at binary-build time.
- **No Starlark-level event listeners.** Aspects can walk the target graph but are not event hooks. Repository rules run during fetch but are per-rule, not global.
- **No IDE-style Tooling API.** BEP is the closest thing, but it's a one-way stream — external consumers can't request more information, only read what the build emits.

---

## 4. Event catalog (Guava `EventBus`)

There are ~130 event classes on the internal bus. Grouped by category, with the file path (all under `src/main/java/com/google/devtools/build/lib/`) and the subsystem that posts them.

### Build lifecycle (posted from `BuildTool`, `BlazeRuntime`)

| Event | Path | Fires when |
|---|---|---|
| `BuildStartingEvent` | `buildtool/buildevent/` | Build initialization; carries UUID, options, workspace |
| `BuildCompleteEvent` | `buildtool/buildevent/` | Build finished; carries `BuildResult` + exit code |
| `BuildInterruptedEvent` | `buildtool/buildevent/` | Ctrl-C |
| `CommandStartEvent` | `runtime/` | Every command begins (build, test, clean, query, …) |
| `CommandCompleteEvent` | `runtime/` | Every command ends |
| `AfterCommandEvent` | `runtime/` | Post-command bookend |
| `CommandPrecompleteEvent` | `buildtool/` | Cleanup hook before command complete |
| `CrashEvent` | `runtime/` | Build crashed |

### Loading phase (`pkgcache/`, `skyframe/`)

| Event | Fires when |
|---|---|
| `LoadingPhaseStartedEvent` | Loading begins |
| `TargetParsingCompleteEvent` | Pattern parsing done — has parsed labels, filtered targets, test suite expansions |
| `LoadingPhaseCompleteEvent` | Package loading done |
| `TargetParsingPhaseTimeEvent` | Timing info |
| `ParsingFailedEvent` / `LoadingFailureEvent` | Failures |

### Analysis phase (`analysis/`)

| Event | Fires when |
|---|---|
| `AnalysisPhaseStartedEvent` | `BuildView.beginAnalysisPhase` |
| `AnalysisPhaseCompleteEvent` | Analysis done — targets configured, actions constructed, duration |
| `TargetConfiguredEvent` | Per-target after configuration |
| `TargetCompleteEvent` | Per-target after analysis; carries output groups, test params, root causes |
| `AnalysisFailureEvent` / `AnalysisRootCauseEvent` | Analysis failures (de-duped root cause) |
| `MakeEnvironmentEvent` | Global make environment ready |
| `TopLevelConfigRequestedEvent`, `ConfigurationTransitionEvent`, `ConfigurationValueEvent`, `BuildConfigurationEvent` | Configuration lifecycle |
| `NoBuildEvent`, `NoBuildRequestFinishedEvent` | No-op builds |

### Execution phase (`buildtool/buildevent/`, `skyframe/`)

| Event | Fires when |
|---|---|
| `ExecutionStartingEvent` | `ExecutionTool.execute` |
| `ExecutionPhaseCompleteEvent` | Execution done — carries duration |
| `ExecutionFinishedEvent` | Skyframe execution finished |
| `ExecutionProgressReceiverAvailableEvent` | Progress receiver installed |

### Actions (`actions/`) — posted by `SkyframeActionExecutor`

| Event | Fires when |
|---|---|
| `ActionStartedEvent` | Action starts — carries `Action` + start nanos |
| `ActionCompletionEvent` | After action completes (success or failure) |
| `ActionExecutedEvent` | Full result — action, exception, stdout/stderr paths, primary output, timing |
| `ActionSuccessEvent` | After successful action |
| `CachedActionEvent` | Action cache hit |
| `ScanningActionEvent` / `StoppedScanningActionEvent` | Input discovery |
| `SchedulingActionEvent`, `RunningActionEvent`, `CachingActionEvent` | Fine-grained scheduling states |
| `ActionProgressEvent`, `DiscoveredInputsEvent` | In-flight progress |
| `ActionUploadStartedEvent` / `ActionUploadFinishedEvent` | Remote cache upload |
| `ActionResultReceivedEvent`, `InjectedActionExecutionEvent` | Remote-injected results |
| `ActionChangePrunedEvent`, `SharedActionEvent` | Incremental / shared-action optimizations |
| `ActionExecutionInactivityEvent` | Stall detection — no actions completing |
| `SpawnExecutedEvent` | Spawn completed |

### Spawns (`exec/`)

| Event | Fires when |
|---|---|
| `SpawnSchedulingEvent`, `SpawnExecutingEvent`, `SpawnProgressEvent`, `SpawnCheckingCacheEvent` | Individual spawn (process) lifecycle |

### Tests (`buildtool/buildevent/`, test framework)

| Event | Fires when |
|---|---|
| `TestFilteringCompleteEvent` | After test filtering — active targets, tests to run, skipped |
| `TestingCompleteEvent` | All test execution done |
| `TestAttempt` | Per test attempt |
| `TestSummary` | Aggregate result across attempts / shards |
| `CoverageArtifactsKnownEvent` | Coverage artifacts determined |

### Repository / fetch (`repository/`, `bazel/repository/`, `bazel/bzlmod/`)

| Event | Fires when |
|---|---|
| `RepositoryFailedEvent` | Repo fetch/resolution failed |
| `RepositoryResolvedEvent` | Repo resolved |
| `DownloadProgressEvent` | Download progress — URL, bytes, total |
| `DownloadCacheHitEvent` | Cached download used |
| `FetchEvent` | External resource fetch — URL + success |
| `RegistryFileDownloadEvent` | Bzlmod registry download |
| `WorkspaceRuleEvent` | Workspace rule evaluated |

### Metrics / system (`metrics/`, `platform/`, `runtime/`)

| Event | Fires when |
|---|---|
| `BuildMetricsEvent` | The big protobuf of all metrics (actions, memory, targets, workers, network) |
| `MemoryPressureEvent` | Memory pressure detected during build |
| `SystemMemoryPressureEvent`, `SystemCPUSpeedEvent`, `SystemDiskSpaceEvent`, `SystemThermalEvent`, `SystemSuspensionEvent`, `SystemLoadAdvisoryEvent` | Host advisories |

### Command line / info (`runtime/`, `analysis/`, `runtime/events/`)

| Event | Fires when |
|---|---|
| `CommandLineEvent`, `OriginalUnstructuredCommandLineEvent`, `GotOptionsEvent`, `UpdateOptionsEvent` | Command-line parsing lifecycle |
| `BuildMetadataEvent`, `BuildInfoEvent`, `ExecRootEvent`, `GotProjectFileEvent`, `InputFileEvent` | Build context info |

### Post-build (`buildtool/buildevent/`)

| Event | Fires when |
|---|---|
| `CriticalPathEvent` | Critical path analysis |
| `ConvenienceSymlinksIdentifiedEvent` | Workspace symlink ops |
| `ExecRequestEvent` | `bazel run` — exec request constructed |
| `RunBuildCompleteEvent` | `bazel run` build finished |
| `StartingAqueryDumpAfterBuildEvent`, `ProfilerStartedEvent` | Post-build tooling |

### Skyframe-specific (`skyframe/`, `skyframe/rewinding/`, `skyframe/serialization/`)

| Event | Fires when |
|---|---|
| `ConfigurationPhaseStartedEvent` | Config phase begins |
| `AnalysisCacheClearEvent` | Analysis cache cleared |
| `ToplevelAspectsIdentifiedEvent` | Top-level aspects known |
| `ActionRewoundEvent` | Action rewound for retry |
| `SkyValueUploadedEvent` | Remote analysis-cache upload |

---

## 5. The Build Event Protocol wire schema

`src/main/java/com/google/devtools/build/lib/buildeventstream/proto/build_event_stream.proto`.

`BuildEvent` is a message with a `oneof payload`:

| Payload | Contains |
|---|---|
| `Progress` | Buffered stdout / stderr |
| `BuildStarted` | UUID, tool version, command, workspace, PID |
| `Aborted` | `AbortReason` — `USER_INTERRUPTED`, `TIMEOUT`, `OUT_OF_MEMORY`, `INTERNAL`, `LOADING_FAILURE`, … |
| `PatternExpanded` | Target pattern → labels |
| `Configuration` | Mnemonic, platform, CPU, make vars |
| `TargetConfigured` | Kind, test size, tags |
| `ActionExecuted` | Success, exit code, stdout/stderr paths, command line, failure details |
| `NamedSetOfFiles` | Deduped artifact set (nested references) |
| `TargetComplete` | Success, output groups, directory outputs, tags, test timeout |
| `TestResult` | Status, duration, cache flags, output files, timing |
| `TestProgress` | URI to running test |
| `TestSummary` | Overall status, counts, log files |
| `TargetSummary` | Unified target + test summary |
| `BuildFinished` | Exit code, timestamp, failure details |
| `BuildToolLogs` | Profiler output, log files |
| `BuildMetrics` | Full metrics protobuf |
| `WorkspaceStatus` | Key/value from `--workspace_status_command` |
| `WorkspaceConfig` | Exec root |
| `BuildMetadata` | Custom metadata map |
| `ConvenienceSymlinksIdentified` | Symlink create/delete ops |
| `ExecRequestConstructed` | `bazel run` — cwd, argv, env |
| `SkyValueUploaded` | Remote analysis cache upload |
| `UnstructuredCommandLine`, `StructuredCommandLine`, `OptionsParsed` | Command-line variants |
| `Fetch` | External fetch success |

Events form a DAG via `BuildEventId` — each event announces the IDs of child events it will spawn, so consumers can detect stream completion.

---

## 6. The Reporter / EventHandler channel

Runs alongside the `EventBus` for console-style log events.

`CommandEnvironment` constructs:

```java
this.reporter = new Reporter(new EventBusEventHandler(eventBus));
```

`EventBusEventHandler` ignores `handle()` calls but forwards `post(Postable)` to the bus. Net effect: `reporter.post(...)` reaches EventBus subscribers *and* every handler, while `reporter.handle(Event.info(...))` only reaches handlers.

Registering a handler from a `BlazeModule`:

```java
@Override
public void beforeCommand(CommandEnvironment env) {
  env.getReporter().addHandler(event -> {
    if (event.getKind() == EventKind.ERROR) { /* capture */ }
  });
}
```

`UiEventHandler` (the terminal UI) is registered the same way — later in command startup via `env.setUiEventHandler(...)`. It also `@Subscribe`s to EventBus events for high-level progress rendering.

Console-related flags (`UiOptions.java`): `--color`, `--curses`, `--show_progress`, `--show_timestamps`, `--ui_actions_shown`, `--ui_event_filters` (per-`EventKind` filter with `+KIND` / `-KIND` syntax), `--experimental_ui_max_stdouterr_bytes`.

---

## 7. `CommandEnvironment` — the module's toolbox

Everything a `BlazeModule` gets from `beforeCommand(env)`:

- **Events:** `getEventBus()`, `getReporter()`, `getReporterOutErr()`
- **Options:** `getOptions()` (call `.getOptions(MyOptions.class)`), `getStartupOptionsProvider()`, `getInvocationPolicy()`
- **Command:** `getCommand()`, `getCommandName()`, `getCommandId()` (UUID), `getBuildRequestId()`
- **Workspace:** `getWorkspace()`, `getOutputBase()`, `getExecRoot()`, `getDirectories()`
- **Skyframe:** `getSkyframeExecutor()`, `getSkyframeBuildView()`, `getPackageManager()`
- **Runtime:** `getRuntime()`, `getBlazeWorkspace()`, `getClientEnv()`, `getClock()`

---

## 8. Which channel to use when

| Goal | Use |
|---|---|
| React to fine-grained build events in-process (metrics, side effects) | `BlazeModule` + `EventBus` `@Subscribe` |
| Ship events to an external system (CI dashboard, build scan service) | BEP — `--bes_backend` or `--build_event_json_file` |
| Emit or capture console-style log messages | `Reporter` + `EventHandler` |
| Hook into a well-defined build phase (before / after command, after analysis) | `BlazeModule` lifecycle methods |
| Add a new spawn strategy or action context | `BlazeModule.registerSpawnStrategies` / `registerActionContexts` |
| Contribute new command-line flags | `BlazeModule.getCommandOptions` / `getCommonCommandOptions` / `getStartupOptions` |
| Run a shell script once per build | `--workspace_status_command` |

---

## 9. Rough mapping to Gradle

| Gradle | Bazel |
|---|---|
| `Plugin<Project>` / `Plugin<Settings>` | `BlazeModule` |
| `BuildListener`, `TaskExecutionListener` | `@Subscribe` on Guava `EventBus` |
| `BuildEventsListenerRegistry.onTaskCompletion` | `@Subscribe` on `ActionExecutedEvent` / `TargetCompleteEvent` |
| Tooling API — external `ProgressListener` | Build Event Protocol (`--bes_backend`, `--build_event_json_file`) |
| `FlowAction` — build-completion side effects | `BlazeModule.afterCommand` + `@Subscribe BuildCompleteEvent` |
| `gradle.projectsEvaluated { … }` | `BlazeModule.afterAnalysis` |
| `StandardOutputListener` | `Reporter.addHandler` with `EventKind.STDOUT` / `STDERR` filter |
| Init script (`~/.gradle/init.gradle`) | **No equivalent** — modules are compile-time wired |
| Auto-applied plugin (`AutoAppliedPluginRegistry`) | **No equivalent** — no discovery mechanism at all |
| Custom Gradle distribution with bundled init scripts | Fork Bazel or build a custom launcher `java_binary` with your modules |

The core structural difference: **Bazel has no user-facing plug-in surface.** Everything is a `BlazeModule`, and the module list is baked into the binary at build time. If you want custom event handling, you either (a) accept BEP as the external boundary, or (b) ship your own Bazel binary.

---

## 10. Minimum-viable module

```java
public class MyModule extends BlazeModule {
  private EventBus eventBus;
  private Reporter reporter;

  @Override
  public ImmutableList<Class<? extends OptionsBase>> getCommonCommandOptions() {
    return ImmutableList.of(MyOptions.class);
  }

  @Override
  public void beforeCommand(CommandEnvironment env) {
    this.eventBus = env.getEventBus();
    this.reporter = env.getReporter();
    eventBus.register(this);
    reporter.handle(Event.info("MyModule active"));
  }

  @Subscribe @AllowConcurrentEvents
  public void onAction(ActionExecutedEvent e) { /* ... */ }

  @Subscribe
  public void onBuildComplete(BuildCompleteEvent e) {
    reporter.handle(Event.info("exit code: " + e.getResult().getDetailedExitCode()));
  }

  @Override
  public void afterCommand() {
    eventBus.unregister(this);
  }
}
```

Then add the class to the module list passed to `BlazeRuntime.main(...)` in whichever `java_binary` produces your Bazel binary, and it fires on every command.
