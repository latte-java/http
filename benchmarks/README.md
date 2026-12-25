# Benchmarks

Automated benchmarking framework for comparing java-http against other Java HTTP server implementations.

The latest results are in [`BENCHMARKS.md`](BENCHMARKS.md).

## Prerequisites

- **Java 25+** with `JAVA_HOME` set (e.g., `export JAVA_HOME=/opt/homebrew/opt/openjdk@25`). The `self` server depends on the root `org.lattejava:http` build, which targets Java 25 bytecode.
- **Latte** build tool (`latte` on PATH)
- **wrk** HTTP benchmark tool (`brew install wrk` on macOS)
- **jq** for JSON processing (`brew install jq` on macOS)
- **h2load** (optional) for HTTP/2 scenarios (`brew install nghttp2` on macOS). The runner skips `h2-*` scenarios gracefully when h2load is absent.

## Quick Start

```bash
# Set the JAVA_HOME (this assumes you have the javaenv shell helper installed)
javaenv shell 25

# The standard run: all servers, all scenarios, 30s each, three trials, cooling down before each server.
# Takes almost three hours. Use it for results you publish or compare; see "Running on EC2" for the same run there.
./run-benchmarks.sh --cooldown --trials 3

# The same, then regenerate BENCHMARKS.md and the root README summary
./run-benchmarks.sh --cooldown --trials 3 --update

# Quick smoke test
./run-benchmarks.sh --servers self --scenarios hello --quick

# Compare two runs; exits 1 if any server/scenario lost 5 % or more requests/sec
./compare-results.sh results/<before>.json results/<after>.json
```

## Servers Under Test

| Server           | Directory         | Description                                      |
|------------------|-------------------|--------------------------------------------------|
| `self`           | `self/`           | java-http (the project being benchmarked)        |
| `jdk-httpserver` | `jdk-httpserver/` | JDK built-in `com.sun.net.httpserver.HttpServer` |
| `jetty`          | `jetty/`          | Eclipse Jetty 12.0.x embedded server             |
| `netty`          | `netty/`          | Netty 4.1.x with HTTP codec                      |
| `tomcat`         | `tomcat/`         | Apache Tomcat 11.0.x embedded                    |

All servers implement the same endpoints on port 8080:
- `GET /` - No-op (reads body, returns empty 200 response)
- `GET /no-read` - No-op (does not read body, returns empty 200 response)
- `GET /hello` - Returns "Hello world"
- `GET /file?size=N` - Returns N bytes of generated content (default 1MB)
- `POST /load` - Base64-encodes request body and returns it

## Usage

```
./run-benchmarks.sh [OPTIONS]

Options:
  --servers <list>     Comma-separated server list (default: all)
  --scenarios <list>   Comma-separated scenario list (default: all)
  --label <name>       Label for the results file
  --output <dir>       Output directory (default: benchmarks/results/)
  --duration <time>    Duration per scenario (default: 30s)
  --trials <n>         Number of trials per scenario (default: 1)
  --quick              5s per scenario (smoke runs; same as --duration 5s)
  --no-build           Skip the server builds (reuse each server's build/dist)
  --cooldown           Before each server, wait until the CPU is back within 2°C of its temperature
                       before the first build, so run order gives no server an edge.
                       On Linux it pauses 60s before each one instead.
                       Strongly recommended for any run you compare or publish.
  --cooldown-pause <s> Seconds --cooldown pauses on Linux (default: 60)
  --update             Run update-benchmarks.sh on the results when the run completes
  -h, --help           Show this help
```

### Examples

```bash
# All servers, hello scenario only, 10s
./run-benchmarks.sh --scenarios hello --duration 10s

# Compare self vs netty
./run-benchmarks.sh --servers self,netty --scenarios hello,baseline --duration 10s

# Full suite with a label (results saved as results/2026-02-17-m4-full.json)
./run-benchmarks.sh --label m4-full --duration 30s

# Single server quick check
./run-benchmarks.sh --servers self --scenarios hello --duration 5s
```

## Scenarios

### HTTP/1.1 (wrk)

| Scenario           | Endpoint                 | Threads | Connections | Purpose                         |
|--------------------|--------------------------|---------|-------------|---------------------------------|
| `baseline`         | `GET /`                  | 12      | 100         | No-op throughput ceiling        |
| `hello`            | `GET /hello`             | 12      | 100         | Small response body             |
| `post-load`        | `POST /load`             | 12      | 100         | POST with body, Base64 response |
| `large-file`       | `GET /file?size=1048576` | 4       | 10          | 1MB response throughput         |
| `high-concurrency` | `GET /`                  | 12      | 1000        | Connection pressure             |
| `mixed`            | Rotates endpoints        | 12      | 100         | Real-world mix                  |
| `browser-headers`  | `GET /`                  | 12      | 100         | Realistic browser header set    |

### HTTP/2 (h2load — requires `brew install nghttp2`)

h2load uses h2c prior-knowledge (plaintext HTTP/2 without an upgrade handshake). The canonical h2 workload is *few TCP connections × many concurrent streams*, which has no direct h1.1 equivalent.

| Scenario                         | Endpoint                          | Threads | TCP Connections | Streams/conn | Total in-flight | Purpose                                                                           |
|----------------------------------|-----------------------------------|---------|-----------------|--------------|-----------------|-----------------------------------------------------------------------------------|
| `h2-hello`                       | `GET /hello`                      | 1       | 1               | 100          | 100             | Baseline h2 throughput — single connection, many streams                          |
| `h2-high-stream-concurrency`     | `GET /hello`                      | 4       | 10              | 100          | 1000            | Many-streams-per-conn (backend / proxy shape) — favors event-loop demux           |
| `h2-high-connection-concurrency` | `GET /hello`                      | 4       | 500             | 2            | 1000            | Many-conns-few-streams (browser / CDN shape) — same in-flight, different topology |
| `h2-compute`                     | `GET /compute?rounds=5000`        | 4       | 10              | 100          | 1000            | CPU-bound — chained SHA-256 ~500us–1ms/req; protocol becomes <20% of cost         |
| `h2-io`                          | `GET /io?ms=10`                   | 4       | 10              | 100          | 1000            | Blocking-IO simulation — 10ms sleep per request; tests thread/IO model under wait |
| `h2-stream`                      | `GET /stream?size=131072`         | 4       | 10              | 100          | 1000            | 128KB response, handler forces per-8KB flush — tests honor-flush wire path        |
| `h2-large-response`              | `GET /large-response?size=131072` | 4       | 10              | 100          | 1000            | 128KB response, handler writes once — server chooses framing                      |

#### Scenario design notes

Each h2 scenario was chosen to stress a specific axis of server design. The number that comes out is meaningful only in the context of the workload it was meant to expose — there is no single "h2 throughput" measurement.

- **`h2-hello`** — baseline. Tiny request, tiny response, one TCP connection, 100 multiplexed streams. Measures the per-stream + per-frame overhead with all batching effects intact and zero application work. Useful as a sanity / warmup number, not as a peer-comparison headline.

- **`h2-high-stream-concurrency`** (10 conn × 100 streams) — the canonical h2 multiplexing showcase. Maps to backend service-to-service traffic where a small pool of pinned HTTP/2 connections carries lots of concurrent requests, or to reverse-proxy / API-gateway shapes. This is **Netty's home field**: a single event-loop thread demuxes 100 streams per socket inline, which is the exact pattern its `Http2MultiplexHandler` was built for. Worker-pool servers (Tomcat, Jetty) pay per-stream dispatch cost; Latte pays per-stream virtual-thread mount cost.

- **`h2-high-connection-concurrency`** (500 conn × 2 streams) — inverse topology, same 1000 in-flight. Maps to browser-facing or CDN traffic, where each end-user maintains one or a few connections and the server sees lots of distinct sockets. Tests accept-loop throughput, connection-state bookkeeping, and the kernel's pending-SYN backlog. **Tomcat is structurally disadvantaged here** because its connection per-thread / per-worker model doesn't scale to many concurrent sockets the way a virtual-thread or event-loop model does. Latte's virtual-thread-per-connection design and Netty's event-loop both handle this shape cleanly; both also depend on `SO_BACKLOG` being above the connection count.

- **`h2-compute`** (chained SHA-256 × 5000 rounds, ~500µs–1ms CPU per request) — protocol-overhead-stress-test inverted. By making the handler genuinely CPU-bound, this scenario reduces the protocol stack to <20% of per-request cost. Differences here largely reflect **how much fixed overhead each server adds on top of the actual work**. Useful as a "what does this server do in a real app" reading.

- **`h2-io`** (`Thread.sleep(10ms)`) — simulates a downstream call (DB query, cache lookup, microservice fetch). **Architectural model is everything here**. Latte's virtual threads park essentially for free; Netty's `ctx.executor().schedule()` schedules the response asynchronously without blocking the event loop; **Tomcat and Jetty pay their worker-pool size as a hard ceiling** — at default 200 worker threads and 10ms sleep, theoretical max throughput is 20k RPS regardless of CPU, network, or anything else. This scenario maps most directly to "what happens when an app handler waits for IO," which is what real apps do constantly. Tomcat / Jetty numbers here will jump if you increase their worker-pool sizes; the architectural ceiling does not.

- **`h2-stream`** (128KB body, handler forces per-8KB `flush()`) — tests the **honor-flush wire path**. The handler explicitly writes 16 × 8KB chunks with `OutputStream.flush()` between each. Latte and Jetty honor `flush()` literally — each call drains the buffer into a DATA frame and enqueues it for the wire. Tomcat treats servlet `flush()` as a hint and largely ignores it; Netty's bench handler sends a `FullHttpResponse` and lets the codec fragment. So **this scenario partially measures wire-level fidelity to handler intent**, not raw throughput. The right baseline for "honor-flush throughput" is Latte and Jetty; the Tomcat / Netty numbers here are a "what they do when asked to chunk" reading.

- **`h2-large-response`** (128KB body, single `write()`) — counterpart to `h2-stream`. Handler writes the entire body once and lets `close()` push it to the wire; the server chooses how to fragment into DATA frames (HTTP/2 `MAX_FRAME_SIZE` typically 16KB). This is what most "large response" endpoints actually look like in practice (file downloads, JSON dumps, response bodies built from a buffer). **Netty's `h2-large-response` should match its `h2-stream`** (it uses `FullHttpResponse` for both); the gap between `h2-stream` and `h2-large-response` for Latte / Jetty quantifies the cost of honoring per-chunk flush.

#### Handler-level asymmetries to be aware of when reading the data

The benchmark `LoadHandler` is implemented separately for each server (in `benchmarks/self/`, `benchmarks/netty/`, `benchmarks/jetty/`, `benchmarks/tomcat/`) using each server's idiomatic API. A few asymmetries are deliberate and worth knowing:

- **Latte / Tomcat / Jetty** call `Thread.sleep(ms)` directly for `/io`. Latte parks the virtual thread; Tomcat / Jetty park a worker-pool thread. **Netty cannot use `Thread.sleep`** — that would block the event loop and stall every stream on the channel. Netty uses `ctx.executor().schedule()` to dispatch the response asynchronously. This is the fair Netty-idiomatic equivalent; production Netty code would do the same.

- **`/stream` chunked write**: Latte and Jetty actually emit per-chunk DATA frames on the wire. Tomcat's servlet `flush()` is a hint the container can ignore; for the 8KB chunks in our `/stream` handler Tomcat likely coalesces. Netty's handler doesn't chunk at all — it sends `FullHttpResponse` and the HTTP/2 codec fragments into MAX_FRAME_SIZE-bounded DATA frames automatically.

- **`/compute` on Netty runs on the event loop thread**. CPU-heavy work in a Netty handler is normally offloaded to an executor in production, but for this benchmark we keep it on the event loop (simplest implementation; matches the rest of the handler). The 500µs–1ms of SHA work doesn't starve other streams long enough to matter for throughput, but production Netty deployments with longer handlers would offload. Latte / Tomcat / Jetty don't have this concern — their handlers are blocking-style by design.

- **`HttpObjectAggregator(10 MB)`** on Netty (h2c + TLS pipelines) means the request body is fully buffered before the handler runs. For the bodyless GETs in our scenarios this is free, but it does add a setup cost not present in Latte's handler.

- **JVM args** for each server come from each `benchmarks/<vendor>/build/dist/start.sh` (or `catalina.sh` for Tomcat). Heap / GC / virtual-thread settings are intentionally left at each server's default rather than uniformly tuned — the point of the comparison is "what does this server do out of the box," not "after careful tuning." Numbers may move 10–25% with vendor-specific tuning (Tomcat in particular benefits from a larger `maxThreads` for `h2-io`).

Per-vendor h2c support:

| Server           | HTTP/2 support                             | Notes                                                                                                                                                            |
|------------------|--------------------------------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| `self` (Latte)   | h2c prior-knowledge on port 8080           | Enabled in the HTTP/2 implementation branch                                                                                                                      |
| `jetty`          | h2c prior-knowledge on port 8080           | `HTTP2CServerConnectionFactory` alongside `HttpConnectionFactory` on the same `ServerConnector`                                                                  |
| `tomcat`         | h2c prior-knowledge + Upgrade on port 8080 | `<UpgradeProtocol className="org.apache.coyote.http2.Http2Protocol"/>` in `server.xml`; Tomcat 11 handles both the `PRI *` preface and the `Upgrade: h2c` header |
| `netty`          | h2c prior-knowledge + Upgrade on port 8080 | `CleartextHttp2ServerUpgradeHandler` detects h2c preface, h1.1 Upgrade, or plain h1.1 — all on one port                                                          |
| `jdk-httpserver` | HTTP/1.1 only — h2-* scenarios skipped     | `com.sun.net.httpserver.HttpServer` has no HTTP/2 support; `run-benchmarks.sh` skips h2-* scenarios for this server                                              |

## Running on EC2

`ec2/bench.sh` runs the suite on a bare metal EC2 instance made with OpenTofu, copies the results into `results/`,
and removes the instance. It needs `tofu`, `ssh`, `jq`, `curl` and AWS credentials in the environment
(`AWS_PROFILE`, or `AWS_ACCESS_KEY_ID` and `AWS_SECRET_ACCESS_KEY`).

```bash
# The standard run: create the instance, run the full suite on the HEAD commit, fetch the results, destroy the instance
./ec2/bench.sh all -- --trials 3

# A short run that checks the whole path; don't publish it
./ec2/bench.sh all -- --servers self,netty --scenarios hello --quick

# One step at a time
./ec2/bench.sh up
./ec2/bench.sh start -- --trials 3
./ec2/bench.sh wait
./ec2/bench.sh fetch
./ec2/bench.sh down
```

This is the same run as `./run-benchmarks.sh --cooldown --trials 3` locally: `bench.sh` adds `--cooldown` itself. Keep
the options the same in both places so the results can be compared. Requests/sec from two different machines measure
the hardware, so between a local and an EC2 run compare the `vs leader` and `vs Latte http` percentages. Use
`compare-results.sh` for runs on the same kind of machine.

The run benchmarks the HEAD commit, sent as a git bundle, so commit tracked changes first; the commit does not have to
be pushed. Results files are labelled `ec2-<instance-type>`. If a step fails, the instance stays up for
`./ec2/bench.sh ssh`, and it terminates itself 8 hours after boot. The region, instance type and lifetime limit are at
the top of `ec2/main.tf`. To publish the results, see [Publishing](#publishing).

## Results

Each run writes `results/YYYY-MM-DDTHH-MM-SSZ[-<label>].json` and copies it to `results/latest.json`. Only
`latest.json` is committed, so the published report can be regenerated from it. Each file records the system,
tool versions, git commit and, with `--cooldown`, the temperature each server started at.

### Comparing Results

```bash
./compare-results.sh results/2026-02-17T20-30-00Z-before.json results/2026-02-17T21-00-00Z-after.json [--threshold N]
```

This prints a Markdown table per server and scenario with requests/sec and P99 latency, averaged over trials,
and the change in each. Rows whose requests/sec moved by 5 % or more (`--threshold` changes that) are flagged
▲ better or ▼ worse, and the script exits 1 if any got worse.

### Publishing

```bash
./update-benchmarks.sh [results-file]   # default: results/latest.json
```

This rewrites the generated sections of [`BENCHMARKS.md`](BENCHMARKS.md) (between the `H1-BENCHMARK` and
`H2-BENCHMARK` markers) and the summary in the root `README.md` (between the `README:PERFORMANCE` markers).

Each scenario ranks competitors best first and shows both the leader and Latte comparisons to one decimal place.
Use plain text for every row. The machine, versions, settings, cooldown and command come from `run-conditions.jq`,
in the report and in the root `README.md`. The http, json and jwt repositories hold identical copies of that file, so
change all three together. A run from before the command was recorded shows a suggested command, labelled as one.
Run `bash test-update-benchmarks.sh` after changing the generator.

After `./ec2/bench.sh all` or `./ec2/bench.sh fetch`, use the publish command printed for the selected full run.
The generator copies the original timestamped file to `results/latest.json`. From the repository root, stage
the source and both reports together and commit them on the same branch.

```bash
git add README.md benchmarks/BENCHMARKS.md benchmarks/results/latest.json
```

### Cooldown

Use `--cooldown` for every run you compare or publish. Servers run one after another, and a machine slows
down as it heats, so without a pause the run order favors the ones that go first. `run-benchmarks.sh` warns when a
full run leaves it out, and the report says so.

On macOS on Apple Silicon, the script waits before each one until the hottest CPU die sensor is back within 2°C of
its reading before the build, for up to 30 minutes. It reads the sensors with `thermal/cpu-temp.swift`, compiled on
first use with `swiftc` from the Xcode Command Line Tools; no root is needed. If the sensors can't be read, the run
stops before the build and says why. The starting temperatures are in the results file and in `BENCHMARKS.md`.

On Linux the script doesn't read a temperature. It pauses 60 seconds before each one instead, on bare metal and
virtual machines alike. The length is an estimate, not a measurement: virtual machines don't normally expose the
host's sensors. `--cooldown-pause <seconds>` changes it, for example to see whether it affects the results. `ec2/bench.sh` always passes
`--cooldown`, because everything it compares runs on one instance. The only runs that don't need it are ones that
give each server a brand new instance.

## Performance testing & profiling (`self`)

`run-benchmarks.sh` answers "how do we compare to Jetty/Netty/Tomcat/Helidon/Undertow?". For
the different question — "did my change to `self` actually help?" — use
`perf-test.sh`. It runs wrk against `self` only, attaches a JFR recording to
the JVM, and emits a single JSON file with both wrk metrics (RPS, latency,
errors) and JFR metrics (allocation rate, GC pauses, peak heap).

```bash
./perf-test.sh                                    # 3 trials × 30s, browser-headers scenario
./perf-test.sh --scenario hello --duration 10s    # tighter loop
./perf-test.sh --baseline perf-results/<earlier>.json   # diff inline at end
./perf-test.sh --detailed                         # add hot methods + alloc sites
./compare-perf.sh perf-results/A.json perf-results/B.json   # diff two existing runs
```

### Agent / human workflow for performance changes

1. Check out `main` (or the parent of the change you're testing).
2. Run a baseline:
   ```bash
   ./perf-test.sh --label before
   ```
3. Apply the change.
4. Run again with the baseline pinned:
   ```bash
   ./perf-test.sh --label after --baseline perf-results/<timestamp>-before.json
   ```
5. Read the inline `=== perf-test delta ===` table. Improvements are green,
   regressions red (when stdout is a TTY).

### Output schema

Each run produces `perf-results/<timestamp>[-label].json` with this shape:

- `summary` — median/min/max for nine metrics across all trials.
- `trials_raw` — per-trial wrk + JFR records, plus the per-trial `.jfr` path.
- `system`, `git` — machine info and the commit being tested (with a `dirty`
  flag set when the working tree has uncommitted changes).
- `detailed` — `null` unless `--detailed` was passed; then an object with
  `hot_methods` (top 20 by sample count) and `alloc_sites` (top 20 by
  allocation event count) drawn from the median-RPS trial.

### What the metrics mean

| Metric                | Direction       | What it tells you                                                                                                                     |
|-----------------------|-----------------|---------------------------------------------------------------------------------------------------------------------------------------|
| `rps`                 | higher = better | Observable throughput at the wrk client. The headline.                                                                                |
| `avg_latency_us`      | lower = better  | Mean per-request latency at the wrk client.                                                                                           |
| `p99_us`              | lower = better  | Tail latency. More sensitive to GC pauses than `avg_latency_us`.                                                                      |
| `errors`              | lower = better  | Sum of wrk's connect/read/write/timeout error buckets. Should be 0 on a healthy run.                                                  |
| `alloc_bytes_per_req` | lower = better  | The closest proxy for "did this change reduce allocations." Normalises by load, so it's stable across runs at slightly different RPS. |
| `alloc_bytes_per_sec` | lower = better  | Raw allocation rate. Useful sanity-check; biased by RPS.                                                                              |
| `gc_pause_ms_total`   | lower = better  | Total time the JVM spent in GC during the recording. Drops when allocation pressure drops.                                            |
| `gc_count`            | lower = better  | Number of collections.                                                                                                                |
| `heap_peak_mb`        | lower = better  | Worst-case heap (max `heap_before_gc`). Catches regressions that grow working set even when alloc rate stays flat.                    |

Direction notes:
- A good change typically moves `alloc_bytes_per_req` and `gc_pause_ms_total`
  down *together*, and pulls `rps` up and `p99_us` down. If `rps` rises but
  allocations don't move, the JIT may have figured something out independently
  of the change — consider `--detailed` to confirm where time and allocations
  are now flowing.
- `errors` jumping above 0 invalidates the run; investigate the server log
  before trusting any of the other deltas.

### Going deeper: opening the JFR in JMC

Each trial's JFR file is kept under `perf-results/<timestamp>[-label]/trial-<n>.jfr`.
Open it in [JDK Mission Control](https://jdk.java.net/jmc/) for richer views
(thread states, lock contention, escape-analysis hints, hot paths). The numeric
summary is enough for go/no-go on a change; JMC is for "where do I attack next."

### Quick checks from the command line

```bash
jfr summary perf-results/<timestamp>/trial-1.jfr
jfr print --events jdk.ExecutionSample --stack-depth 5 \
    perf-results/<timestamp>/trial-1.jfr | head -40
jfr print --events jdk.ObjectAllocationSample --stack-depth 3 \
    perf-results/<timestamp>/trial-1.jfr | head -40
```

## Stress checks (`self`)

Two optional checks look for problems a 30-second throughput run can't show. Neither runs as part of
`run-benchmarks.sh` or the build. Both build `self` first unless given `--no-build`, write to
`stress-results/<timestamp>-<check>[-label]/`, and exit 1 when a check fails.

### Soak

```bash
./soak.sh                              # 1 hour
./soak.sh --duration 12h --interval 5m
./soak.sh --duration 2m --interval 10s # smoke run
```

`soak.sh` runs three loads at once for `--duration`: HTTP/1.1 keep-alive with the `mixed` scenario, HTTP/1.1
connections that each carry one request and close (`--churn-rate` a second, 200 by default), and HTTP/2 with h2load.
The server gets a capped heap (`--heap`, 512m by default) so a leak runs out of memory in hours, not days, and a JFR
recording.

Every `--interval` it records the retained heap after a full GC, RSS, open files, platform threads and the server's
own counts in `samples.csv`. It fails when:

- A load tool reports errors or non-2xx responses. For the churn load only connect errors and timeouts count, since
  wrk counts every server close as a read error.
- Retained heap or platform threads grow more than `--max-growth` percent (25 by default) from the second quarter of
  the run to the last. This needs at least 8 samples.
- After the load stops and the keep-alive timeout passes, a connection is still open, or more than 10 files are open
  beyond the count before the load started.

`--churn-rate 0` opens connections as fast as the client can. That finds memory that scales with connection churn, but
on macOS the client runs out of local ports within a minute and reports connect errors that aren't the server's fault.

### Keep-alive close race

```bash
./keepalive-check.sh                                # Caddy, 5 minutes
./keepalive-check.sh --proxy all --duration 15m     # Caddy, nginx and Envoy, 15 minutes each
```

A reverse proxy keeps its idle connections to the server open for longer than the server's keep-alive timeout (20
seconds by default), so the server closes them. A request the proxy sends on a connection the server is closing
fails, and the client gets a 502 or 503 from the proxy. The check runs the proxy in Docker with a longer idle timeout
(`--proxy-idle`, 60s) than the server's (`--server-idle`, 2000 ms), then sends one request at a time, each about
`--server-idle` after the last, plus or minus `--jitter-ms`. Requests alternate between GET and POST, because proxies
retry a failed GET on their own and don't retry a POST. Every request that doesn't get a 200 is listed, and
`<proxy>.csv` has each request's gap and status.

## Building Individual Servers

Each server can be built independently using Latte:

```bash
# Most servers
cd benchmarks/<server> && latte clean app

# Tomcat (different target)
cd benchmarks/tomcat && latte clean tomcat

# Start a server manually
cd benchmarks/<server>/build/dist && ./start.sh
```

## Files in this directory

- `run-benchmarks.sh` runs the suite: build each server, start it, run every scenario, then write a results file.
- `update-benchmarks.sh` regenerates `BENCHMARKS.md` and the root README summary from a results file.
- `compare-results.sh` diffs two results files.
- `BENCHMARKS.md` is the published report.
- `perf-test.sh` and `compare-perf.sh` profile `self` alone with JFR (see above).
- `soak.sh` and `keepalive-check.sh` are the optional stress checks; `keep-alive/` holds the proxy configs the second
  one uses.
- `scenarios/` holds the wrk Lua scripts; `h2load-scenarios/` the h2load ones.
- `<server>/` holds each server's Latte project and handler.
- `ec2/` holds the OpenTofu definition and scripts that run the suite on an EC2 instance.
- `run-conditions.jq` renders the run conditions and command for both reports.
- `thermal/cpu-temp.swift` reads the CPU die temperature for `--cooldown`.
- `results/` holds results files; only `latest.json` is committed. `stress-results/` isn't committed.
