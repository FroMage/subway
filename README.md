# Subway

A faster, more reliable Maven artifact publishing system. Replaces the traditional per-file HTTP PUT upload model with a negotiate/upload/commit protocol that streams all artifacts over a single non-blocking HTTP connection.

## The Problem

Publishing a large Maven project like Quarkus (~800 modules, ~5000 files) to Maven Central is slow and fragile. The standard Maven deploy plugin uploads each artifact as an individual HTTP PUT request. At ~50ms latency per round trip, that's over 4 minutes of pure network waiting before counting transfer time. If any upload fails mid-release, recovery is manual and error-prone.

## The Solution

Subway replaces the upload protocol with three phases:

### 1. Negotiate

Client sends a manifest (path + size + SHA-256 for every artifact) to the server. Server responds with which files it still needs. On a first upload, that's everything. On a retry after a failure, it's only the files that didn't make it.

```
POST /api/v2/negotiate

{"releaseId":"my-release","entries":[
  {"path":"io/quarkus/sample/1.0/sample-1.0.jar","size":8192,"sha256":"a1b2c3..."},
  ...
]}

→ {"needAll":true,"needed":[],"alreadyHave":0}       # first upload
→ {"needAll":false,"needed":["..."],"alreadyHave":47} # retry after failure
```

### 2. Stream Upload

Client streams only the needed files as binary frames over a single chunked HTTP request. Each file is encoded as `[2-byte path len][path UTF-8][4-byte content len][content]`. The server parses frames on the Vert.x event loop without blocking a worker thread, persisting each file atomically as it arrives.

```
POST /api/v2/upload-async?releaseId=my-release
Content-Type: application/octet-stream
Transfer-Encoding: chunked

[binary frames...]

→ {"received":4527,"failed":0}
```

If the connection drops, the client reconnects and goes back to step 1. The server reports what it already has, and only the remainder gets re-sent. Each retry uploads strictly less data, guaranteeing convergence.

### 3. Commit

Client sends a commit request. Server verifies every manifest entry is present and checksums match, then atomically publishes.

```
POST /api/v2/commit

{"releaseId":"my-release"}

→ {"success":true,"message":"v2 upload: 4527 files, 139.2 MB in 2.1s","missing":[]}
```

See `benchmarks.txt` for upload strategy comparisons and resilience testing details.

## Project Structure

```
maven-subway/
├── client/                Standalone upload client (Vert.x, no Maven dependency)
├── cli/                   JBang-compatible CLI (login, gpg, namespace)
├── maven-transport/       Njord publisher plugin ("subway")
├── extension/             Maven core extension bundling Njord + Subway
└── webapp/                Quarkus Renarde web app — upload server
    └── src/main/java/rest/
        ├── UploadResource.java            Negotiate + commit endpoints
        ├── AsyncUploadRoute.java          Vert.x async upload route
        └── StagingService.java            Transactional file persistence
```

### Endpoints

| Endpoint | Class | Description |
|----------|-------|-------------|
| `POST /api/v2/negotiate` | `UploadResource` | Accept manifest, return needed files |
| `POST /api/v2/upload-async` | `AsyncUploadRoute` | Stream binary frames, non-blocking |
| `POST /api/v2/commit` | `UploadResource` | Validate and publish |

### client

A standalone Java client for the Subway upload protocol. Depends only on `vertx-core` — no Maven, no gRPC, no protobuf. Provides `SubwayClient` with `negotiate`, `upload`, and `commit` methods. Used by the Maven transport for publishing and by the webapp tests for integration testing.

### maven-transport

A [Njord](https://github.com/maveniverse/njord) publisher that plugs into the existing Maven extension infrastructure. It implements `ArtifactStorePublisherSupport` and is discovered via Sisu (`@Named("subway")`). Adapts Maven artifact iteration to the `SubwayClient` API.

## CLI

Subway includes a command-line tool for server setup: authentication, GPG key registration, and namespace claiming.

### Installing with JBang

[JBang](https://www.jbang.dev) lets you install the CLI as a regular command:

```bash
# Install (one-time)
jbang app install --name subway io.quarkus.subway:subway-cli:1.0.0-SNAPSHOT

# Now 'subway' is available as a command
subway --help
```

If you don't have JBang, install it first: `curl -Ls https://sh.jbang.dev | bash -s - app setup`

### `subway setup`

One-command project setup. Runs login, GPG registration, project configuration, and namespace claiming in sequence. Skips any step that's already done.

```bash
# From your project root (where pom.xml is):
subway setup --server http://localhost:8080
```

What it does:

1. **Login** — If no token exists in `~/.m2/settings.xml`, runs the device login flow
2. **GPG** — Auto-detects your GPG key and registers it (skips if no GPG keyring)
3. **Project config** — Creates `.mvn/extensions.xml` and `.mvn/maven.config` with the Subway/Njord settings
4. **Namespace** — Reads the groupId from `pom.xml` and claims it. In DEV/TEST mode, also mocks DNS and verifies automatically

| Flag | Default | Description |
|------|---------|-------------|
| `--server` | *(saved)* | Subway server URL (required on first run, saved for later) |
| `--server-id` | `subway` | Maven server ID |
| `--token-name` | `MVN` | Name for the token |
| `--replace-token` | `false` | Force obtaining a new token even if one exists |
| `--no-browser` | `false` | Don't open the browser automatically |
| `--gpg-fingerprint` | *(auto-detect)* | GPG key fingerprint |

You can also run it directly without installing:

```bash
jbang io.quarkus.subway:subway-cli:1.0.0-SNAPSHOT login --server https://subway.example.com
```

JBang resolves the artifact and its dependencies from your local Maven repository and Maven Central. Build the CLI module first (`mvn install -f cli/`) so the artifact is available locally.

### `subway login`

Authenticates with a Subway server and saves the token to `~/.m2/settings.xml`.

```bash
subway login --server https://subway.example.com
```

The command will:
1. Request a device code from the server
2. Open your browser to the approval page (or print the URL if `--no-browser` is set)
3. Display a short code (e.g. `ABCD-1234`) to enter in the browser
4. Poll until you approve, then save the token and server URL

The server URL is saved to `~/.config/subway/config.properties` so subsequent commands (`subway gpg`, `subway namespace`, etc.) don't need `--server`.

Once complete, your `~/.m2/settings.xml` will contain:

```xml
<servers>
    <server>
        <id>subway</id>
        <password>sbwy_...</password>
    </server>
</servers>
```

This is the same format used by Maven Central tokens. The `<id>` matches the server ID in your project's `distributionManagement`.

#### Options

| Flag | Default | Description |
|------|---------|-------------|
| `--server` | *(saved)* | Subway server URL (required on first login, saved for later) |
| `--server-id` | `subway` | Maven `<server><id>` to store the token under |
| `--token-name` | `MVN` | Name for the token (visible in the web UI) |
| `--replace` | `false` | Replace an existing token |
| `--no-browser` | `false` | Don't open the browser automatically |

#### Examples

```bash
# Basic login
subway login --server https://subway.example.com

# Login with a custom server ID (useful if you have multiple Subway instances)
subway login --server https://staging.subway.example.com --server-id subway-staging

# Replace an expired token
subway login --server https://subway.example.com --replace

# CI/headless — print the URL instead of opening a browser
subway login --server https://subway.example.com --no-browser
```

### `subway gpg`

Registers a GPG public key with the server. The key must be published to [keys.openpgp.org](https://keys.openpgp.org/upload) first — upload your key there and verify your email address. Do **not** use `gpg --send-keys` as it strips email addresses from the key. The server fetches the key by fingerprint.

Re-registering the same key refreshes it from the keyserver (useful after updating expiry or adding UIDs).

```bash
# Auto-detect from your GPG keyring (uses default key, or first available)
subway gpg

# Register a specific key by fingerprint
subway gpg 1A2B3C4D5E6F7A8B9C0D1E2F3A4B5C6D7E8F9A0B
```

| Flag | Default | Description |
|------|---------|-------------|
| `--server` | *(saved)* | Subway server URL (uses saved server from `subway login` if omitted) |
| `--server-id` | `subway` | Maven server ID for token lookup |
| `FINGERPRINT` | *(auto-detect)* | GPG key fingerprint (positional argument) |

### `subway namespace`

Claims and verifies group ID namespaces. Verification uses DNS TXT records — the same model as Maven Central.

```bash
# Claim a namespace
subway namespace claim io.quarkus

# The server responds with a DNS TXT record to add:
#   Add to quarkus.io: subway-verification=a1b2c3d4e5f6g7h8

# After adding the DNS record, verify:
subway namespace verify io.quarkus

# List your namespaces
subway namespace list
```

| Subcommand | Description |
|------------|-------------|
| `claim GROUP_ID` | Claim a namespace and get the DNS verification token |
| `verify GROUP_ID` | Check the DNS TXT record and mark as verified |
| `list` | List all your namespaces with verification status |

## Configuring a Project to Use Subway

The setup requires the core extension, the Njord plugin, a deployment repository target, Njord properties, and authentication. The Subway web UI also has a [setup guide](/docs/setup) with troubleshooting tips.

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

### 3. Add distributionManagement

Your project POM must have a `distributionManagement` section so Maven's deploy plugin knows where to send artifacts. If your parent POM already provides one (e.g. `quarkiverse-parent` v15 or earlier), you can skip this step.

If your parent POM does **not** define `distributionManagement` (e.g. `quarkiverse-parent` v22+), add it to your project POM:

```xml
<distributionManagement>
    <repository>
        <id>subway</id>
        <url>njord:</url>
    </repository>
    <snapshotRepository>
        <id>subway</id>
        <url>njord:</url>
    </snapshotRepository>
</distributionManagement>
```

The `njord:` URL tells Njord to intercept the deploy directly — no real HTTP endpoint is needed. The `id` must match the server ID in your `settings.xml` (see step 5).

**Alternative: CLI flags instead of POM changes.** If you don't want to modify the POM, pass the deployment repository via `.mvn/maven.config` or the command line:

```
-DaltDeploymentRepository=subway::njord:
-DaltSnapshotDeploymentRepository=subway::njord:
```

Both approaches are equivalent. The POM approach is cleaner; the CLI approach avoids POM changes.

### 4. Configure Njord properties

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

### 5. Authenticate

**Option A: CLI login (recommended)**

```bash
subway login --server https://subway.example.com
```

This opens your browser, you approve in the web UI, and the token is saved to `~/.m2/settings.xml` automatically. See the [CLI](#cli) section for installation.

**Option B: Manual token**

Create a Personal Access Token (PAT) from the Subway web UI under Account > Security Settings. The raw token is shown once at creation time — copy it immediately. Add it to your `settings.xml`:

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

**Option C: command-line property**

```bash
-Dnjord.publisher.subway.token=sbwy_YOUR_TOKEN_HERE
```

The command-line property takes precedence over settings.xml if both are set.

### 6. Publish

With the extension, plugin, properties, and token in place:

```bash
mvn deploy
```

That's it. Njord intercepts the deploy, stages artifacts locally, then publishes them to Subway. If the connection drops mid-upload, re-run the same command — the server remembers what it already received and only the remainder gets re-sent.

## Namespace Verification

Before publishing, users must verify ownership of the groupId namespace they want to publish to. This follows the same model as Maven Central.

### How it works

1. **Claim** — User enters a groupId (e.g. `io.quarkus`) in Account > Security.
2. **DNS proof** — Subway generates a verification token and asks the user to add a DNS TXT record to the corresponding domain (groupId segments reversed: `io.quarkus` → `quarkus.io`).
3. **Verify** — User clicks "Check DNS", Subway queries the TXT records and confirms the token is present.
4. **Enforce** — On every publish, each module's groupId must fall under a verified namespace owned by the publishing user.

### Hierarchical ownership

Verifying `io.quarkus` grants permission to publish `io.quarkus`, `io.quarkus.http`, `io.quarkus.anything.nested`, etc. There is no need to verify sub-namespaces separately.

### Most-specific-wins rule

When namespace claims overlap, the most specific (longest) matching namespace takes priority. This mirrors how DNS subdomain delegation works:

- User A verifies `com.example` (proves ownership of `example.com`)
- User B verifies `com.example.teamb` (proves ownership of `teamb.example.com`)

Result:
- A can publish to `com.example`, `com.example.core`, `com.example.util`, etc.
- B can publish to `com.example.teamb` and anything below it.
- A **cannot** publish to `com.example.teamb` — B's more specific claim takes priority.

This is the correct behavior because the owner of `example.com` can delegate `teamb.example.com` to someone else via DNS. The ability to set a TXT record on `teamb.example.com` is legitimate proof of authority over that subdomain, independent of who controls the parent domain.

### GroupId-to-domain mapping

| GroupId | Domain | DNS TXT record |
|---------|--------|----------------|
| `io.quarkus` | `quarkus.io` | `subway-verification=<token>` |
| `com.example` | `example.com` | `subway-verification=<token>` |
| `com.example.teamb` | `teamb.example.com` | `subway-verification=<token>` |
| `org.apache.maven` | `maven.apache.org` | `subway-verification=<token>` |

## Building

```bash
# Build the client, CLI, and transport
mvn install -pl client,cli,maven-transport

# Run the protocol tests
mvn test -f integration-tests/

# Build the webapp
mvn install -f webapp/ -DskipTests

# Run the webapp in dev mode (needs Docker for PostgreSQL Dev Services)
mvn quarkus:dev -f webapp/

# Run upload tests
mvn test -f webapp/ -Dtest=UploadResourceTest -Dtest-containers -Dstart-containers

# Run CLI tests
mvn test -f cli/
```
