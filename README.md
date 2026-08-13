# Subway

A faster, more reliable Maven artifact publishing system. Replaces the traditional per-file HTTP PUT upload model with a negotiate/upload/commit protocol that streams all artifacts over a single non-blocking HTTP connection.

## The Problem

Publishing a large Maven project like Quarkus (~800 modules, ~5000 files) to Maven Central is slow and fragile. The standard Maven deploy plugin uploads each artifact as an individual HTTP PUT request. At ~50ms latency per round trip, that's over 4 minutes of pure network waiting before counting transfer time. If any upload fails mid-release, recovery is manual and error-prone.

Quarkus already uses [Njord](https://github.com/maveniverse/njord) to stage artifacts locally and upload them as a single ZIP bundle to Sonatype Central Portal. This solves the round-trip problem but introduces a new one: if the connection drops during a large ZIP upload, you start over from scratch. There's no resume, no partial progress.

## The Solution

Subway replaces the upload protocol with three phases:

### 1. Negotiate

Client sends a manifest (path + size + SHA-256 for every artifact) to the server. Server responds with which files it still needs. On a first upload, that's everything. On a retry after a failure, it's only the files that didn't make it or failed their checksum.

```
POST /api/v2/negotiate
Content-Type: application/json

{"releaseId":"my-release","entries":[
  {"path":"io/quarkus/sample/1.0/sample-1.0.jar","size":8192,"sha256":"a1b2c3..."},
  ...
]}

→ {"needAll":true,"needed":[],"alreadyHave":0}       # first upload
→ {"needAll":false,"needed":["..."],"alreadyHave":47} # retry after failure
```

### 2. Stream Upload

Client streams only the needed files as binary frames over a single chunked HTTP request. Each file is encoded as `[2-byte path len][path UTF-8][4-byte content len][content]` — a simple length-prefixed protocol with no compression overhead. The server parses frames incrementally on the Vert.x event loop without blocking a worker thread, recording each file atomically as it arrives.

```
POST /api/v2/upload-async?releaseId=my-release
Content-Type: application/octet-stream
Transfer-Encoding: chunked

[binary frames...]

→ {"received":4527,"failed":0}
```

If the connection drops, the client reconnects and goes back to step 1. The server reports what it already has, and only the remainder gets re-sent. Each retry uploads strictly less data, guaranteeing convergence.

### 3. Commit

Client sends a commit request. Server verifies every manifest entry is present and checksums match, then atomically publishes. If anything is missing, the response says what — client loops back to step 1.

```
POST /api/v2/commit
Content-Type: application/json

{"releaseId":"my-release"}

→ {"success":true,"message":"v2 upload: 4527 files, 139.2 MB in 2.1s","missing":[]}
```

## Upload Strategy Benchmarks

We benchmarked six upload strategies against the full Quarkus project (4527 files, 139 MB, 3073 modules) on localhost:

| Strategy | Time | Buffers in memory? | Resumable? | Blocks threads? |
|----------|------|--------------------|------------|-----------------|
| ZIP via REST (DEFLATED) | 1.6s | Yes, full 120 MB | No | Yes |
| Binary REST (raw frames) | 1.8s | No, piped stream | Yes | Yes (server worker) |
| Streaming REST (STORED ZIP) | 1.9s | No, piped stream | Yes | Yes (server worker) |
| **Async REST (Vert.x chunked)** | **2.1s** | **No, chunked** | **Yes** | **No** |
| Per-file gRPC | 89.0s | No | Yes | No |
| Per-module gRPC | 90.2s | No | Yes | No |

### Why We Selected Async REST

The async Vert.x chunked approach is the default upload strategy. At 2.1s it's marginally slower than the blocking alternatives (1.8–1.9s) on localhost, but it's the best choice for production for three reasons:

1. **No thread blocking.** The server processes frames on the Vert.x event loop using `request.handler(chunk -> ...)`. The blocking alternatives use `@Blocking` + `InputStream`, tying up a worker thread for the entire upload duration. Under concurrent load (multiple publishers uploading simultaneously), the async approach scales without exhausting the worker thread pool.

2. **No piped streams.** The blocking client strategies use `PipedOutputStream` → `PipedInputStream` → `HttpClient` with a background writer thread. The async client uses Vert.x `HttpClientRequest.setChunked(true)` and writes frames directly — no background thread, no pipe buffer, no coordination between producer and consumer threads.

3. **Resumable.** Like the other streaming strategies, each file is recorded atomically via `UploadState.recordReceived()` the moment its checksum is verified. A connection failure mid-upload preserves all progress. The in-memory ZIP approach buffers the entire payload before processing — a failure means re-uploading everything.

The 0.3s difference from binary REST (1.8s vs 2.1s) comes from Vert.x chunked transfer overhead vs. raw piped streams. On a real network with non-zero latency, this difference disappears — the bottleneck becomes bandwidth, not framing overhead.

### Why Not the Others

**In-memory ZIP** (1.6s): Fastest on localhost, but requires buffering the entire 120 MB payload in server memory. No partial progress — if the connection drops after 99% of bytes are transferred, nothing is recorded and the entire upload restarts. Unacceptable for a production repository receiving large releases.

**Binary REST / Streaming ZIP** (1.8–1.9s): Good performance with streaming and resumability, but both the client and server block threads. The server uses `@Blocking` annotation, consuming a worker thread for the entire upload. The client spawns a background writer thread and pipes through `PipedInputStream`. Works fine for single uploads but doesn't scale under concurrent load.

**Per-file and per-module gRPC** (~89-90s): 50x slower. The bottleneck is protobuf serialization and gRPC framing overhead per message, not data volume or HTTP round trips. gRPC's streaming API adds significant per-message cost that dominates when sending thousands of small files.

**Why not compress?** 96% of the data (134 MB of 139 MB) is JAR files, which are already ZIP-compressed. DEFLATE on pre-compressed data achieves only 3.7% compression while burning CPU cycles.

## Resilience Testing

We tested four failure scenarios across every upload strategy, each with 20 files:

| Scenario | What happens | Files preserved? |
|----------|-------------|-----------------|
| Server exception at 25% (after 5 files) | Server throws `RuntimeException` mid-parse | Yes — 5 of 20 |
| Server exception at 90% (after 18 files) | Server throws `RuntimeException` near end | Yes — 18 of 20 |
| Server drops connection (after 10 files) | Server calls `connection.close()` silently | Yes — 10 of 20 |
| Client disconnects (after 10 files) | Client sends 10 complete frames + truncated header | Yes — 10 of 20 |

In every scenario, the server atomically recorded files received before the failure. Re-negotiation correctly returned only the missing files, the retry uploaded only what was needed, and the final commit succeeded.

### How Resilience Works

The key design property is that `UploadState.recordReceived(releaseId, path, size)` is called immediately after each file's SHA-256 checksum is verified, before the next file is parsed. The state is stored in a `ConcurrentHashMap` — each file write is an atomic `Set.add()`. There is no batch commit of received files; each one is durable the instant it's verified.

This means:
- A server crash after file N preserves files 1 through N
- A client disconnect after file N preserves files 1 through N
- A truncated final frame is simply discarded (incomplete frames never pass checksum verification)
- Re-negotiate after any failure returns `alreadyHave: N` and `needed: [remaining files]`
- The retry uploads strictly fewer files, guaranteeing convergence

No server-side code changes were needed to support resilience — the protocol is inherently resumable by design.

## Project Structure

```
maven-subway/
├── proto/                 Shared protobuf definitions (subway.proto)
├── maven-transport/       Njord publisher plugin ("subway")
├── extension/             Maven core extension bundling Njord + Subway
├── webapp/                Quarkus Renarde web app — upload server
│   └── src/main/java/rest/
│       ├── UploadResource.java            Negotiate + commit endpoints (always active)
│       ├── AsyncUploadRoute.java          Vert.x async upload route (always active)
│       ├── UploadState.java               Shared upload state singleton
│       └── AlternativeUploadResource.java Benchmark-only: ZIP + binary endpoints
└── integration-tests/     Protocol-level tests against a fake gRPC server
```

### Active Endpoints (default profile)

| Endpoint | Class | Description |
|----------|-------|-------------|
| `POST /api/v2/negotiate` | `UploadResource` | Accept manifest, return needed files |
| `POST /api/v2/upload-async` | `AsyncUploadRoute` | Stream binary frames, non-blocking |
| `POST /api/v2/commit` | `UploadResource` | Validate and publish |

### Benchmark Endpoints (`-Dquarkus.profile=benchmarks`)

The alternative upload strategies are preserved in `AlternativeUploadResource` and gated by `@IfBuildProfile("benchmarks")`. They compile in every build but are only registered as CDI beans when the benchmarks profile is active. This keeps the default deployment focused on the async path while allowing performance comparisons.

| Endpoint | Strategy |
|----------|----------|
| `POST /api/upload-zip` | Buffered ZIP (v1, `byte[]` body) |
| `POST /api/v2/upload` | Streaming ZIP (STORED, `@Blocking`) |
| `POST /api/v2/upload-binary` | Binary frames (`@Blocking`) |

The corresponding client-side benchmark methods are in `AlternativeBenchmarks.java` (not called from `doPublish()`).

### maven-transport

A [Njord](https://github.com/maveniverse/njord) publisher that plugs into the existing Maven extension infrastructure. It implements `ArtifactStorePublisherSupport` and is discovered via Sisu (`@Named("subway")`). The transport uses the async Vert.x REST path (negotiate/upload/commit) for all publishing. A benchmark mode (`-Dnjord.publisher.subway.benchmarks=true`) runs all upload strategies and logs timing comparisons.

### Tests

| Test class | Profile | Tests | What it covers |
|------------|---------|-------|----------------|
| `UploadResourceTest` | default | 10 | Async upload: happy path, checksum rejection, many files, 4 resilience scenarios, 3 auth tests |
| `AlternativeUploadTest` | benchmarks | 16 | ZIP + binary: protocol flow, edge cases, 8 resilience scenarios, 2 auth tests |
| `SubwayGrpcServiceTest` | default | — | gRPC negotiate/stream/commit protocol |
| `SubwayPublishTest` | — | — | End-to-end against `FakeSubwayService` |

## Technical Decisions

| Decision | Rationale |
|---|---|
| Async Vert.x route for uploads | Non-blocking I/O on both client and server; scales under concurrent load without thread exhaustion |
| Binary frame protocol, not ZIP | Simpler parsing, no compression overhead on pre-compressed JARs, easier incremental parsing on the event loop |
| Negotiate/upload/commit protocol | Resumable by design — each retry uploads strictly less data, guaranteeing convergence |
| SHA-256 checksums in manifest | Server validates integrity without trusting the transport; corrupted files stay in the "needed" list automatically |
| Njord publisher, not a standalone tool | Zero pom.xml changes in consuming projects; reuses Njord's local staging, artifact store API, and `mvn deploy` workflow |
| `@IfBuildProfile("benchmarks")` for alternatives | Code compiles in every build (catches regressions) but doesn't bloat the default deployment |
| Quarkus Renarde for the server | Server-rendered UI for browsing/managing the repository; Renarde provides controllers + Qute templates on top of Quarkus |
| PostgreSQL + Hibernate ORM Panache | Metadata storage for releases, artifacts, staging state; Panache for concise entity code |
| Java 17 target | Matches Maven 3.9.x minimum; Quarkus supports 17+ |

## Configuring a Project to Use Subway

Three things are needed: the core extension, the Njord plugin, and Njord properties. The Subway web UI also has a [setup guide](/docs/setup) with troubleshooting tips.

### 1. Add the core extension

In your project's `.mvn/extensions.xml`:

```xml
<extensions>
    <extension>
        <groupId>io.quarkus.subway</groupId>
        <artifactId>subway-njord-extension</artifactId>
        <version>1.0.0-SNAPSHOT</version>
    </extension>
</extensions>
```

If you have a standalone Njord extension, replace it — this one includes Njord.

### 2. Add the Njord plugin

In your project's `pom.xml`, add the Njord plugin with the Subway transport:

```xml
<build>
    <plugins>
        <plugin>
            <groupId>eu.maveniverse.maven.plugins</groupId>
            <artifactId>njord</artifactId>
            <version>0.9.9</version>
            <dependencies>
                <dependency>
                    <groupId>io.quarkus.subway</groupId>
                    <artifactId>subway-maven-transport</artifactId>
                    <version>1.0.0-SNAPSHOT</version>
                </dependency>
            </dependencies>
        </plugin>
    </plugins>
</build>
```

If your project uses `pluginManagement`, add it there too so child modules inherit the configuration.

### 3. Configure Njord properties

Create `.mvn/maven.config` in your project root. Maven reads this file automatically and applies the flags to every invocation from that project:

```
-Dnjord.releaseUrl=njord:
-Dnjord.snapshotUrl=njord:
-Dnjord.autoPublish=true
-Dnjord.publisher=subway
-Dnjord.publisher.subway.serverTarget=localhost:8080
```

These tell Njord to intercept `mvn deploy`, stage artifacts locally, then publish them to Subway automatically. Set `serverTarget` to your Subway server's host and port.

All properties can also be passed directly on the command line. Command-line flags and `.mvn/maven.config` are equivalent — Maven merges them, with explicit CLI flags taking precedence.

#### Property reference

| Property | Description |
|----------|-------------|
| `njord.releaseUrl` | Set to `njord:` to redirect release deploys to a local Njord store |
| `njord.snapshotUrl` | Set to `njord:` to redirect snapshot deploys to a local Njord store |
| `njord.autoPublish` | When `true`, automatically publish after deploy completes |
| `njord.publisher` | Publisher name — set to `subway` |
| `njord.publisher.subway.serverTarget` | Subway server address in `host:port` form |
| `njord.publisher.subway.token` | PAT for authentication (prefer `settings.xml` instead) |
| `njord.publisher.subway.benchmarks` | When `true`, run all upload strategies and log timing |

### 4. Authenticate

Create a Personal Access Token (PAT) from the Subway web UI under Account > Security Settings. The raw token is shown once at creation time — copy it immediately.

**Option A: settings.xml (recommended)**

```xml
<settings>
    <servers>
        <server>
            <id>subway</id>
            <password>sbwy_YOUR_TOKEN_HERE</password>
        </server>
    </servers>
</settings>
```

This follows the same pattern as Maven Central tokens. The password can be [encrypted](https://maven.apache.org/guides/mini/guide-encryption.html) with `mvn --encrypt-password`.

**Option B: command-line property**

```bash
-Dnjord.publisher.subway.token=sbwy_YOUR_TOKEN_HERE
```

The command-line property takes precedence over settings.xml if both are set.

### 5. Publish

With the extension, plugin, properties, and token in place:

```bash
mvn deploy
```

That's it. Njord intercepts the deploy, stages artifacts locally, then publishes them to Subway. If the connection drops mid-upload, re-run the same command — the server remembers what it already received and only the remainder gets re-sent.

Without `.mvn/maven.config`, pass everything on the command line:

```bash
mvn deploy -DskipTests \
    -Dnjord.releaseUrl=njord: \
    -Dnjord.snapshotUrl=njord: \
    -Dnjord.autoPublish=true \
    -Dnjord.publisher=subway \
    -Dnjord.publisher.subway.serverTarget=localhost:8080 \
    -Dnjord.publisher.subway.token=sbwy_YOUR_TOKEN_HERE
```

## Building

```bash
# Build the transport plugin
mvn install -f maven-transport/

# Run the protocol tests
mvn test -f integration-tests/

# Build the webapp
mvn install -f webapp/ -DskipTests

# Run the webapp in dev mode (needs Docker for PostgreSQL Dev Services)
mvn quarkus:dev -f webapp/

# Run async upload tests (7 tests, default profile)
mvn test -f webapp/ -Dtest=UploadResourceTest -Dtest-containers -Dstart-containers

# Run alternative upload tests (14 tests, benchmarks profile)
mvn test -f webapp/ -Dtest=AlternativeUploadTest -Dtest-containers -Dstart-containers
```
