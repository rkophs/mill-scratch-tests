# Gradle Event Hooks

How to react to things that happen during a Gradle build: what events are exposed, which interfaces implement each one, and — critically — *where* you can plug an implementation into the runtime.

Source references point at the Gradle source tree (`gradle/gradle` on GitHub, cloned locally at `~/code/gradle`).

---

## 1. What kinds of events can be captured

| Category | Examples |
|---|---|
| **Build lifecycle** | settings about to load, settings evaluated, projects loaded, projects evaluated, build finished |
| **Project evaluation** | before / after each `Project` object is evaluated |
| **Task graph** | task graph populated (i.e. all tasks known and ordered) |
| **Task execution** | before / after each task, before / after each task action |
| **Dependency resolution** | before / after a `Configuration` is resolved |
| **Logging / output** | chunks written to stdout / stderr |
| **Tooling API operations** | fine-grained start / progress / finish events for tasks, tests, downloads, transforms — the same events IDEs subscribe to |
| **Build work result** | overall success / failure at the end of the build (Flow API) |
| **Build operations** (internal) | low-level `BuildOperationListener` — not public API; used by Gradle itself and by the Develocity agent |

---

## 2. The interfaces you implement

### Classic listener interfaces

Many of these are still on the API surface but are **deprecated under the configuration cache**.

| Interface | Callbacks | Status |
|---|---|---|
| `org.gradle.BuildListener` | `beforeSettings`, `settingsEvaluated`, `projectsLoaded`, `projectsEvaluated`, `buildFinished` | `buildFinished` deprecated; others OK. `BuildAdapter` is a no-op base class. |
| `org.gradle.api.ProjectEvaluationListener` | `beforeEvaluate`, `afterEvaluate` | Supported |
| `org.gradle.api.execution.TaskExecutionGraphListener` | `graphPopulated` | Supported (fires at end of config phase) |
| `org.gradle.api.execution.TaskExecutionListener` | `beforeExecute`, `afterExecute` | **Deprecated** — incompatible with config cache |
| `org.gradle.api.execution.TaskActionListener` | `beforeActions`, `afterActions` | **Deprecated** — incompatible with config cache |
| `org.gradle.api.artifacts.DependencyResolutionListener` | `beforeResolve`, `afterResolve` | Supported |
| `org.gradle.api.logging.StandardOutputListener` | `onOutput(CharSequence)` | Supported |

### Modern, configuration-cache-safe interfaces

| Interface | Callback | Use for |
|---|---|---|
| `org.gradle.tooling.events.OperationCompletionListener` | `onFinish(FinishEvent)` | Reacting to individual task / test / etc. finishing. **Must be implemented on a `BuildService`.** |
| `org.gradle.api.flow.FlowAction<P>` | `execute(P parameters)` | Side effects at build completion. The intended replacement for `BuildListener.buildFinished`. Incubating since 8.1. |
| `org.gradle.api.invocation.GradleLifecycle` (methods `beforeProject`, `afterProject`) | takes `IsolatedAction<Project>` | Config-cache-safe replacement for the `Gradle.beforeProject { }` closures. Since 8.8. |

---

## 3. Where can you register a listener?

**Short answer: no, a build script is one of several sites — and often the *wrong* site.** Some events fire before build scripts even run, so registering there is useless. Here is the full menu, in the order that Gradle encounters them.

### 3a. Init scripts — the earliest hook

Run before *anything* else. Sources:

- `~/.gradle/init.gradle` (or `.gradle.kts`)
- Any file in `~/.gradle/init.d/`
- Files passed via `gradle -I <script>`
- Init scripts packaged inside a custom Gradle distribution (`GRADLE_HOME/init.d/`)

The script receives a `gradle` variable (the `Gradle` object). You can register anything on it, including hooks that fire during settings evaluation — which no other script site can catch.

```groovy
// ~/.gradle/init.d/repos.gradle
gradle.settingsEvaluated { settings ->
    // Runs after settings.gradle but before projects are created
}

gradle.projectsLoaded { gradle ->
    gradle.allprojects {
        repositories { mavenCentral() }
    }
}

gradle.addListener(new MyBuildListener())
```

Entry point: `Gradle.addListener(Object)` at `subprojects/core-api/src/main/java/org/gradle/api/invocation/Gradle.java:352`.

### 3b. Settings scripts (`settings.gradle`)

Run after init scripts, before any project is evaluated. Same `gradle` object available.

```groovy
// settings.gradle
gradle.settingsEvaluated { println "settings done" }
gradle.projectsLoaded    { println "projects instantiated" }
```

Useful because it can still catch `settingsEvaluated`, `projectsLoaded`, and everything downstream. Cannot catch `beforeSettings` (already fired).

### 3c. Build scripts (`build.gradle`) — often too late

Runs during project evaluation. Anything that has already fired (settings, projects loaded) is unreachable. Task graph and task execution hooks still work.

```groovy
// build.gradle
gradle.taskGraph.whenReady { graph -> ... }   // still fine
gradle.projectsEvaluated  { ... }             // fine (fires after this script)
gradle.beforeSettings { ... }                 // useless — already happened
```

### 3d. Binary plugins

A plugin is a class implementing `Plugin<T>` — the target type dictates where it can be applied.

- `Plugin<Settings>` — applied from `settings.gradle` via `apply plugin:` or `plugins { id "..." }`. Can register settings/lifecycle hooks and can inject `FlowScope`.
- `Plugin<Project>` — applied from a `build.gradle`. Most common. Can inject `BuildEventsListenerRegistry` and `FlowScope`.
- `Plugin<Gradle>` — applied from an init script. Rare in user code; used by Develocity-style tooling that wants global reach.

```java
public class MyPlugin implements Plugin<Project> {
    @Inject
    public abstract BuildEventsListenerRegistry getEvents();

    @Override public void apply(Project project) {
        Provider<MyService> svc = project.getGradle().getSharedServices()
            .registerIfAbsent("myEvents", MyService.class, s -> {});
        getEvents().onTaskCompletion(svc);
    }
}
```

Plugin interface: `subprojects/core-api/src/main/java/org/gradle/api/Plugin.java:25`.

### 3e. Auto-applied plugins — no script needed

A plugin can insert itself into the build **without any script calling `apply`**. Gradle has a first-class extension point for this: `AutoAppliedPluginRegistry`.

- Interface: `subprojects/core/src/main/java/org/gradle/plugin/management/internal/autoapply/AutoAppliedPluginRegistry.java:31` — `getAutoAppliedPlugins(Project)` and `getAutoAppliedPlugins(Settings)`.
- Real example: the Develocity plugin. `GradleEnterpriseAutoAppliedPluginRegistry` at `platforms/enterprise/enterprise/src/main/java/org/gradle/internal/enterprise/impl/GradleEnterpriseAutoAppliedPluginRegistry.java:51` conditionally returns a `PluginRequest` for the Develocity plugin when flags like `--scan` or `--develocity-url` are present.

This is *not* a general Java `ServiceLoader` mechanism — Gradle discovers auto-apply candidates through this internal registry, not through `META-INF/services`.

### 3f. Tooling API clients — out-of-process registration

The most different case: an **external process** (an IDE, a CI runner, a custom launcher) can register listeners on a build it launches, without touching any of the scripts above.

```java
try (ProjectConnection connection = GradleConnector.newConnector()
        .forProjectDirectory(new File(".")).connect()) {
    BuildLauncher build = connection.newBuild().forTasks("build");
    build.addProgressListener(event -> System.out.println(event.getDescription()),
                              OperationType.TASK);
    build.run();
}
```

Entry point: `LongRunningOperation.addProgressListener(...)` at `platforms/ide/tooling-api/src/main/java/org/gradle/tooling/LongRunningOperation.java:284` and following overloads.

This is how IntelliJ, Android Studio, Eclipse Buildship, and Develocity get their event streams. The events cross the daemon boundary via the Tooling API protocol.

### 3g. BuildService + `BuildEventsListenerRegistry` (in-build, modern)

The recommended way to observe **task completion** from inside a build. The listener is a `BuildService` — instantiated by Gradle, lifetime managed for you, config-cache-safe.

```java
abstract class TaskEvents
        implements BuildService<BuildServiceParameters.None>,
                   OperationCompletionListener {
    @Override public void onFinish(FinishEvent event) {
        if (event instanceof TaskFinishEvent tfe) { /* ... */ }
    }
}
```

Register from a plugin (a script *can* call `services.registerIfAbsent`, but obtaining `BuildEventsListenerRegistry` requires `@Inject` — practically this belongs in a plugin).

Entry point: `BuildEventsListenerRegistry.onTaskCompletion(Provider<? extends OperationCompletionListener>)` at `subprojects/core-api/src/main/java/org/gradle/build/event/BuildEventsListenerRegistry.java:51`.

### 3h. Flow API — build-completion side effects

The newest, most restricted, and most config-cache-friendly path. `FlowAction<P>` runs at build completion with access to declared inputs (including `FlowProviders.getBuildWorkResult()`).

```java
abstract class NotifyPlugin implements Plugin<Settings> {
    @Inject protected abstract FlowScope getFlow();
    @Inject protected abstract FlowProviders getFlowProviders();

    @Override public void apply(Settings s) {
        getFlow().always(SendNotification.class, spec -> {
            spec.getParameters().getResult().set(getFlowProviders().getBuildWorkResult());
        });
    }
}
```

Entry point: `FlowScope.always(...)` at `platforms/core-configuration/core-flow-services-api/src/main/java/org/gradle/api/flow/FlowScope.java:42`. `FlowScope` and `FlowProviders` are injected — available in plugins targeting `Settings`, `Project`, or `Gradle`.

---

## 4. Summary matrix

| Registration site | Can register | Notes |
|---|---|---|
| Init script | Anything on `Gradle`, including `beforeSettings` | Earliest hook |
| Settings script | Everything from `settingsEvaluated` onward | Runs after init |
| Build script | Task-graph and later hooks | Too late for settings/project-loaded |
| `Plugin<Settings>` | Same as settings script + injected `FlowScope`, `BuildEventsListenerRegistry` | The right home for Flow API + settings hooks |
| `Plugin<Project>` | Same as build script + injected services | Most common plugin type |
| `Plugin<Gradle>` | Everything on `Gradle` | Applied from init scripts; used by Develocity |
| Auto-applied plugin | Same as above, no `apply` needed | Via `AutoAppliedPluginRegistry`; how Develocity injects itself |
| Tooling API client | `ProgressListener` for build events | Out-of-process; how IDEs get events |
| `BuildEventsListenerRegistry` | `OperationCompletionListener` on a `BuildService` | Config-cache-safe task-completion hook |
| `FlowScope.always` | `FlowAction<P>` | Config-cache-safe build-completion hook |

---

## 5. Rule of thumb

- Reacting to **each task finishing**? → `BuildService` implementing `OperationCompletionListener`, registered through `BuildEventsListenerRegistry` from inside a plugin.
- Reacting to **the whole build ending** (publish stats, play a sound, send Slack)? → Flow API (`FlowAction` + `FlowProviders.getBuildWorkResult()`).
- Reacting to **project configuration**? → `GradleLifecycle.beforeProject/afterProject` with an `IsolatedAction`, or `ProjectEvaluationListener`.
- Reacting to **settings**? → Only from an init script or a `Plugin<Settings>`.
- Getting events **out of a build into another process** (an IDE, a bot)? → Tooling API `ProgressListener`.
- Building a plugin against Gradle ≥ 7.4 that must work with the configuration cache? → Avoid `BuildListener`, `TaskExecutionListener`, `TaskActionListener`, and `gradle.buildFinished { }` / `taskGraph.beforeTask { }` closures. Use the BuildService or Flow API paths.
