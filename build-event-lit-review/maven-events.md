# Maven Event Hooks

How to react to things that happen during a Maven build: what events are exposed, which interfaces implement each one, and — critically — *where* you can plug an implementation into the runtime.

Source references point at the Apache Maven source tree (`apache/maven` on GitHub, cloned locally at `~/code/maven`). Line numbers reference Maven 4 sources.

> **Common misconception:** Maven event listeners (`EventSpy`) are **not** mojos and are **not** registered from a build `<profile>`. Mojos are plugin goals (`@Mojo` classes); `EventSpy` is a JSR-330 DI component. The mechanism that loads it is **core extensions** — see §3.

---

## 1. What kinds of events can be captured

| Category | Examples |
|---|---|
| **Session lifecycle** | session started / ended, execution request assembled, execution result available |
| **Project lifecycle** | project discovery started, per-project started / succeeded / failed / skipped |
| **Mojo lifecycle** | per-mojo started / succeeded / failed / skipped, forked lifecycle attempts |
| **Settings & toolchains** | settings builder request / result, toolchains builder request / result |
| **Dependency resolution** | before / after project dependency resolution |
| **Repository / Aether** | artifact and metadata resolving / resolved / downloading / downloaded / installing / installed / deploying / deployed / invalid descriptor |
| **Transfers** | per-resource initiated / started / progressed / corrupted / succeeded / failed |
| **Build result** | `MavenExecutionResult` — all projects, per-project `BuildSummary`, aggregated exceptions |

The full canonical list of "execution" event kinds is `ExecutionEvent.Type` (see §4).

---

## 2. The interfaces you implement

### `EventSpy` — the catch-all
`impl/maven-core/src/main/java/org/apache/maven/eventspy/EventSpy.java`, lines 31–71.

```java
public interface EventSpy {
    void init(Context context) throws Exception;
    void onEvent(Object event) throws Exception;   // firehose
    void close() throws Exception;
}
```

Base class with no-op defaults: `AbstractEventSpy` (same package).

`onEvent(Object)` receives every category above — `ExecutionEvent`, `RepositoryEvent`, `MavenExecutionRequest`, `MavenExecutionResult`, `SettingsBuilderRequest/Result`, `ToolchainsBuilderRequest/Result`, `DependencyResolutionRequest/Result`. See the Javadoc on the interface for the full list.

### `ExecutionListener` — lifecycle only
`impl/maven-core/src/main/java/org/apache/maven/execution/ExecutionListener.java`, lines 27–62. 17 callback methods (one per `ExecutionEvent.Type`). Base class with no-op defaults: `AbstractExecutionListener`.

Wired via `MavenExecutionRequest.setExecutionListener(...)`. The CLI's built-in impl is `ExecutionEventLogger` — the source of the `--- plugin:goal @ project ---` lines.

The `EventSpyDispatcher` chains this listener so every `EventSpy` also sees the `ExecutionEvent`s. See `MavenCli.java:1539` — `eventSpyDispatcher.chainListener(executionListener)`.

### Aether `RepositoryListener` and `TransferListener`
`org.eclipse.aether.RepositoryListener` (from Aether, not Maven's tree) — 19 methods covering artifact/metadata resolve/download/install/deploy. Wrapped by `EventSpyRepositoryListener` (`impl/maven-core/src/main/java/org/apache/maven/eventspy/internal/EventSpyRepositoryListener.java`) so `EventSpy`s see them too.

`TransferListener` covers per-byte transfer progress and is wrapped by `MavenTransferListener`.

### Maven 4 `Listener` — experimental plugin-facing API
`api/maven-api-core/src/main/java/org/apache/maven/api/Listener.java`, lines 34–36:

```java
@FunctionalInterface public interface Listener {
    void onEvent(@Nonnull Event event);
}
```

Registered from mojo/plugin code via `Session.registerListener(Listener)` / `unregisterListener(...)`. Event type enum is `api/maven-api-core/.../EventType.java` — 17 values, same ordinal as `ExecutionEvent.Type`. Bridged to `EventSpy` by `EventSpyImpl` (`internal/impl/EventSpyImpl.java`).

---

## 3. Where can you register a listener?

**Short answer: `EventSpy` is discovered by DI at container-init time. There is no imperative `setEventSpy(...)` call — the mechanism is "put it on the extensions classloader."**

The dispatcher is `impl/maven-core/src/main/java/org/apache/maven/eventspy/internal/EventSpyDispatcher.java`. It's `@Named @Singleton` and its constructor takes `List<EventSpy>` (lines 43–49). Sisu collects every implementation on the classpath and injects them.

To get your class *onto* that classpath, you use one of the following.

### 3a. `.mvn/extensions.xml` — the canonical way

A file at the project root that lists artifact coordinates. Maven resolves them, creates one isolated `ClassRealm` per extension, and adds them to the container.

```xml
<extensions>
  <extension>
    <groupId>com.example</groupId>
    <artifactId>my-eventspy</artifactId>
    <version>1.0</version>
  </extension>
</extensions>
```

Parsed at `impl/maven-cli/src/main/java/org/apache/maven/cling/invoker/BaseParser.java:480-510` (`readCoreExtensionsDescriptor`). Loaded and realmed at `impl/maven-cli/.../PlexusContainerCapsuleFactory.java:263-315` (`loadCoreExtensions`).

Three files are considered, in this precedence order:
1. `.mvn/extensions.xml` (project)
2. `~/.m2/extensions.xml` (user)
3. `$MAVEN_HOME/conf/extensions.xml` (installation)

### 3b. `-Dmaven.ext.class.path=/path/to/ext.jar` — quick and dirty

Path-separator list of jars added to a single `maven.ext` classrealm. No artifact resolution — jars must already exist locally. Parsed at `impl/maven-cli/.../PlexusContainerCapsuleFactory.java:201-221` (`parseExtClasspath`).

Both mechanisms end up at the same Sisu discovery step, so component visibility is equivalent — the difference is only in classloader isolation and how the bits get onto disk.

### 3c. `<build><extensions>` in `pom.xml` — narrower

Build-scoped extensions apply per-project. Historically used for wagon providers; can technically host an `EventSpy` but doesn't cover events fired before the project is loaded.

### 3d. Programmatic — `MavenExecutionRequest.setExecutionListener(...)`

Only for `ExecutionListener` (not `EventSpy`). Used by the CLI and by embedders (Maven Invoker, IDE integrations) that build their own `MavenExecutionRequest`. Not applicable if you're a user of a stock `mvn` invocation.

### 3e. What's *not* a registration mechanism

- **Not `<profile>` in `settings.xml` or `pom.xml`.** Profiles configure builds; they don't register DI components.
- **Not a plugin `<plugin>` block.** Mojos are goals, not spies.
- **Not `META-INF/services`.** Sisu uses `META-INF/maven/org.apache.maven.api.di.Inject` (an index file generated by `sisu-maven-plugin`), not the JDK `ServiceLoader`.

### Packaging the jar

Add `org.eclipse.sisu:sisu-maven-plugin` with the `main-index` goal to your extension's build. It generates `META-INF/maven/org.apache.maven.api.di.Inject` listing every `@Named` class in the jar. Without that index Sisu won't find your class. Reference example: `its/core-it-suite/src/test/resources/mng-8461/extension/`.

---

## 4. Event catalog

### `ExecutionEvent.Type` — 17 values
`impl/maven-core/src/main/java/org/apache/maven/execution/ExecutionEvent.java`, lines 36–54.

```
ProjectDiscoveryStarted
SessionStarted    SessionEnded
ProjectSkipped    ProjectStarted    ProjectSucceeded    ProjectFailed
MojoSkipped       MojoStarted       MojoSucceeded       MojoFailed
ForkStarted       ForkSucceeded     ForkFailed
ForkedProjectStarted   ForkedProjectSucceeded   ForkedProjectFailed
```

### `ExecutionEvent` fields
`impl/maven-core/.../execution/ExecutionEvent.java` — getters:

| Getter | Returns |
|---|---|
| `getType()` | The event kind (enum above) |
| `getSession()` | `MavenSession` — repos, projects, properties, request, result |
| `getProject()` | current `MavenProject` (may be null before project selection) |
| `getMojoExecution()` | current `MojoExecution` (may be null outside mojo events) |
| `getException()` | failure cause on `*Failed` events, else null |

**No timestamp on the event.** Listeners must call `System.currentTimeMillis()` / `System.nanoTime()` themselves at the start/succeeded/failed boundary.

### Aether `RepositoryEvent`
Fields include `EventType` (Resolving, Resolved, Downloading, Downloaded, Installing, Installed, Deploying, Deployed, ArtifactDescriptorInvalid, ArtifactDescriptorMissing, MetadataInvalid, ...), `getArtifact()`, `getMetadata()`, `getRepository()`, `getFile()`, `getException()`.

### `TransferEvent`
`RequestType` (GET, PUT, GET_EXISTENCE), `EventType` (INITIATED, STARTED, PROGRESSED, CORRUPTED, SUCCEEDED, FAILED), `getResource()`, `getTransferredBytes()`, `getException()`.

### `MavenExecutionResult`
`impl/maven-core/.../execution/MavenExecutionResult.java`:

| Getter | Returns |
|---|---|
| `getProject()` | Top-level project |
| `getTopologicallySortedProjects()` | All projects in reactor order |
| `getDependencyResolutionResult()` | Resolution graph |
| `getExceptions()` | Aggregated errors |
| `getBuildSummary(project)` | Per-project outcome (success/failure/skipped) with duration |

---

## 5. Sync / async / threading / errors

| Listener | Dispatch | Thread | If listener throws |
|---|---|---|---|
| `EventSpy` (via `EventSpyDispatcher.onEvent`) | Synchronous for-loop | The thread that fired the event | Caught + logged; build continues |
| `ExecutionListener` (via `DefaultExecutionEventCatapult.fire`) | Synchronous direct call | Build main thread; **or** worker thread under `-T` | Propagates — can fail the build |
| Aether `RepositoryListener` (via `EventSpyRepositoryListener`) | Synchronous; spy dispatch first, then delegate | Aether resolver thread | Spy exceptions logged only; delegate exceptions propagate |
| Maven 4 `Listener` (via `EventSpyImpl` bridge) | Synchronous | Same as `ExecutionEvent` firing | Caught + logged by `EventSpyImpl` |

**Under `mvn -T4`** (four-way parallel reactor), multiple worker threads may call `EventSpyExecutionListener.mojoStarted / mojoSucceeded / …` concurrently. `EventSpyDispatcher` does no synchronization — implementations must be thread-safe themselves. The same applies to `RepositoryListener` callbacks (Aether resolves dependencies in parallel).

`EventSpyDispatcher.onEvent` (lines 78–89):

```java
public void onEvent(Object event) {
    for (EventSpy eventSpy : eventSpies) {
        try { eventSpy.onEvent(event); }
        catch (Exception | LinkageError e) { logError("notify", e, eventSpy); }
    }
}
```

**Ordering:** `List<EventSpy>` is injected by Sisu in classpath-scan order — deterministic within a JVM but not user-controllable. No `@Priority`. `init` / `onEvent` / `close` all iterate the list in the same forward order.

---

## 6. Rule of thumb

- **Want every event, want to run out-of-tree?** Implement `EventSpy` (extending `AbstractEventSpy`), ship a jar with the Sisu index, install via `.mvn/extensions.xml`.
- **Only need the mojo lifecycle and you control the embedder?** Set an `ExecutionListener` on `MavenExecutionRequest`.
- **Only care about artifact resolution / transfers?** Register a `RepositoryListener` / `TransferListener` on the Aether session — but easier to hook them via `EventSpy.onEvent` since Maven already forwards them.
- **Writing a plugin and want per-session hooks?** Maven 4's `Session.registerListener(Listener)` — but note it's `@Experimental` and limited to `ExecutionEvent`-derived events.

---

## 7. Minimum-viable `EventSpy`

```java
package com.example;

import javax.inject.Named;
import javax.inject.Singleton;
import org.apache.maven.eventspy.AbstractEventSpy;
import org.apache.maven.execution.ExecutionEvent;
import org.eclipse.aether.RepositoryEvent;

@Named @Singleton
public class MyEventSpy extends AbstractEventSpy {

    @Override public void init(Context ctx) { /* read ctx.getData() */ }

    @Override public void onEvent(Object event) {
        if (event instanceof ExecutionEvent ee) {
            switch (ee.getType()) {
                case MojoStarted  -> onMojoStarted(ee);
                case MojoSucceeded, MojoFailed, MojoSkipped -> onMojoEnded(ee);
                case ProjectStarted -> onProjectStarted(ee);
                case SessionEnded   -> onSessionEnded(ee);
                default -> {}
            }
        } else if (event instanceof RepositoryEvent re) {
            // transfer / cache telemetry
        }
    }

    @Override public void close() { /* flush */ }
}
```

Package as a jar with `sisu-maven-plugin`'s `main-index` goal, then either:
- `.mvn/extensions.xml` in each repo,
- `~/.m2/extensions.xml` on every CI runner,
- or `-Dmaven.ext.class.path=/opt/eventspy.jar` on the CLI.
