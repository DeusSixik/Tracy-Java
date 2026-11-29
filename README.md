# Tracy Java

[![CI](https://github.com/DeusSixik/Tracy-Java/actions/workflows/ci.yml/badge.svg)](https://github.com/DeusSixik/Tracy-Java/actions/workflows/ci.yml)
[![JitPack](https://jitpack.io/v/DeusSixik/Tracy-Java.svg)](https://jitpack.io/#DeusSixik/Tracy-Java)

A pure-Java client for the [Tracy profiler](https://github.com/wolfpld/tracy). It speaks the wire protocol of
**Tracy v0.15.0** directly, so you can connect the regular Tracy GUI to any JVM application.

- No JNI, no native libraries, no dependencies.
- Allocation-free and lock-free hot path: a zone costs about as much as two `System.nanoTime()` calls (~40 ns).
- One ring buffer per thread; a single daemon thread compresses (LZ4) and streams events over TCP.
- On-demand mode: events are recorded only while a GUI is connected; you can connect and disconnect at any time.

Requires **Java 21+**.

## 1. Installation

The library is published through [JitPack](https://jitpack.io/#DeusSixik/Tracy-Java). Replace `VERSION` with a
[release tag](https://github.com/DeusSixik/Tracy-Java/releases) (for example `1.0.0`), or use `master-SNAPSHOT`
for the latest commit.

**Gradle (Groovy)**

```groovy
repositories {
    mavenCentral()
    maven { url 'https://jitpack.io' }
}

dependencies {
    implementation 'com.github.DeusSixik:Tracy-Java:VERSION'
}
```

**Gradle (Kotlin)**

```kotlin
repositories {
    mavenCentral()
    maven("https://jitpack.io")
}

dependencies {
    implementation("com.github.DeusSixik:Tracy-Java:VERSION")
}
```

**Maven**

```xml

<repositories>
    <repository>
        <id>jitpack.io</id>
        <url>https://jitpack.io</url>
    </repository>
</repositories>

<dependency>
<groupId>com.github.DeusSixik</groupId>
<artifactId>Tracy-Java</artifactId>
<version>VERSION</version>
</dependency>
```

## Quick start

```java
import dev.sixik.tracy.Tracy;

public final class Game {
    // Register source locations once, as constants.
    private static final int LOC_UPDATE = Tracy.registerLocation("Update", "Game.update", "Game.java", 12, 0x30C030);

    public static void main(String[] args) {
        Tracy.start(8086);              // listen for the Tracy GUI
        while (running) {
            Tracy.zoneBegin(LOC_UPDATE);
            update();
            Tracy.zoneEnd();
            Tracy.frameMark();          // end of a frame
        }
        Tracy.shutdown();               // flush and close the session (also done by a shutdown hook)
    }
}
```

Start the application, open Tracy GUI **v0.15.0** and connect to `127.0.0.1:8086`. On the local network the client
also appears in the GUI's discovery list.

## 2. API

All methods are static on `dev.sixik.tracy.Tracy`. Calls are no-ops while no GUI is connected.
Colors are `0xRRGGBB`; `0` means "default color".

### Lifecycle

| Method                 | Description                                              |
|------------------------|----------------------------------------------------------|
| `start(int port)`      | Opens the TCP port and starts the background worker.     |
| `startLocal(int port)` | Same, but listens on the loopback interface only.        |
| `shutdown()`           | Flushes events, ends the session and stops the worker.   |
| `isConnected()`        | `true` while a GUI is connected and events are recorded. |
| `connectionId()`       | Current connection ID, `0` when disconnected.            |

### Zones

| Method                                                 | Description                                                                                    |
|--------------------------------------------------------|------------------------------------------------------------------------------------------------|
| `registerLocation(name, function, file, line, color)`  | Registers a source location; call once and keep the returned ID. `name` may be `null`.         |
| `zoneBegin(int locId)` / `zoneEnd()`                   | Opens / closes a zone on the current thread.                                                   |
| `zoneBegin(int locId, int conn)` / `zoneEnd(int conn)` | Same, bound to the connection captured when the scope was opened.                              |
| `zoneText(CharSequence)`                               | Adds a text line to the innermost open zone (allocation-free; a reused `StringBuilder` works). |
| `zoneName(CharSequence)`                               | Replaces the display name of the innermost open zone.                                          |
| `zoneColor(int color)`                                 | Overrides the color of the innermost open zone.                                                |
| `zoneValue(long value)`                                | Attaches a number to the innermost open zone.                                                  |

### Frames

| Method                                                      | Description                                                                                |
|-------------------------------------------------------------|--------------------------------------------------------------------------------------------|
| `frameMark()`                                               | Ends a frame of the main frame set.                                                        |
| `registerFrame(String name)`                                | Registers a named frame set and returns its ID.                                            |
| `frameMark(int frameId)`                                    | Ends a frame of a named continuous frame set.                                              |
| `frameMarkStart(int frameId)` / `frameMarkEnd(int frameId)` | Starts / ends a frame of a discontinuous frame set (may be called from different threads). |

### Plots

| Method                                           | Description                                                            |
|--------------------------------------------------|------------------------------------------------------------------------|
| `plot(String name, long / double / float value)` | Adds a sample; pass constant strings (names are matched by reference). |
| `registerPlot(String name)`                      | Registers a plot and returns its ID.                                   |
| `plot(int plotId, long / double value)`          | Adds a sample by ID.                                                   |
| `plot(int plotId, double value, int conn)`       | Adds a delayed sample only to the given connection.                    |

### Messages

| Method                                                                                                           | Description                                                         |
|------------------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------|
| `message(CharSequence text)`                                                                                     | Logs a message (copied into the ring, allocation-free).             |
| `message(CharSequence text, int color)`                                                                          | Logs a colored message.                                             |
| `message(int severity, CharSequence text, int color)`                                                            | Logs a message with severity `SEVERITY_TRACE` ... `SEVERITY_FATAL`. |
| `registerMessage(String text)`                                                                                   | Registers a constant message and returns its ID.                    |
| `messageLiteral(int id)`, `messageLiteral(int id, int color)`, `messageLiteral(int severity, int id, int color)` | Logs a registered message without copying the text.                 |
| `appInfo(String text)`                                                                                           | Adds a line to the trace information; re-sent on every connection.  |

### GPU zones

The client does not talk to a graphics API. You read GPU timestamps yourself (`glQueryCounter`,
`vkCmdWriteTimestamp`, ...) and pass them in.

| Method                                                      | Description                                                                                              |
|-------------------------------------------------------------|----------------------------------------------------------------------------------------------------------|
| `gpuContext(name, type, gpuTimestamp, period, threadBound)` | Registers a GPU context (`GPU_OPENGL`, `GPU_VULKAN`, ...). `period` is the GPU tick length in ns.        |
| `gpuZoneBegin(int ctx, int locId)` / `gpuZoneEnd(int ctx)`  | Opens / closes a GPU zone and returns the query ID to write the timestamp into (`-1` when disconnected). |
| `gpuTime(int ctx, int queryId, long gpuTimestamp)`          | Reports a query result; may be called later and from any thread.                                         |
| `gpuTimeSync(int ctx, long gpuTimestamp)`                   | Re-synchronizes the CPU and GPU clocks.                                                                  |

```java
int ctx = Tracy.gpuContext("GL", Tracy.GPU_OPENGL, currentGpuTicks(), 1.0f, true);

int qBegin = Tracy.gpuZoneBegin(ctx, LOC_DRAW);   // write a GPU timestamp for qBegin

drawScene();

int qEnd = Tracy.gpuZoneEnd(ctx);                 // write a GPU timestamp for qEnd
// ... when the query results are available:
Tracy.

gpuTime(ctx, qBegin, beginTicks);
Tracy.

gpuTime(ctx, qEnd, endTicks);
```

### Diagnostics

| Method         | Description                                                                   |
|----------------|-------------------------------------------------------------------------------|
| `stallCount()` | How many times a thread found its ring buffer full and waited for the worker. |
| `stallNanos()` | Total time spent in those waits. If it grows, increase `-Dtracy.ringSlots`.   |

### System properties

| Property                 | Default           | Description                                                 |
|--------------------------|-------------------|-------------------------------------------------------------|
| `tracy.ringSlots`        | `32768`           | Ring size per thread in 16-byte slots (512 KiB by default). |
| `tracy.broadcast`        | `true`            | Announce the client to Tracy GUIs on the network over UDP.  |
| `tracy.broadcastAddress` | `255.255.255.255` | Broadcast address (`127.255.255.255` with `startLocal`).    |
| `tracy.broadcastPort`    | `8086`            | UDP port of the broadcast.                                  |

## Build commands

| Command                                                               | Description                                                                                            |
|-----------------------------------------------------------------------|--------------------------------------------------------------------------------------------------------|
| `./gradlew build`                                                     | Compiles, runs the tests and builds the jars (library, sources, javadoc).                              |
| `./gradlew test`                                                      | Runs the unit and protocol integration tests.                                                          |
| `./gradlew runManualTest`                                             | Starts a demo application for checking the client in the Tracy GUI (`--args="9000"` for another port). |
| `./gradlew jmh`                                                       | Runs all JMH benchmarks.                                                                               |
| `./gradlew jmh -PjmhInclude=TracyHotPathBenchmark`                    | Runs selected benchmarks.                                                                              |
| `./gradlew jmh -PjmhJvmArgs="-Dtracy.ringSlots=4194304" -PjmhForks=4` | Passes extra JVM flags / fork count to JMH.                                                            |
| `./gradlew publishToMavenLocal`                                       | Installs the library into the local Maven repository.                                                  |

## Releasing

CI runs `./gradlew build` on Linux and Windows for every push and pull request. To publish a release, push a version
tag:

```bash
git tag 1.0.0
git push origin 1.0.0
```

The release workflow tests the tag, creates a GitHub release with the jars and builds the tag on JitPack. A tag with
a suffix (`1.1.0-rc.1`) is published as a pre-release.
