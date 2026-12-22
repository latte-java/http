# Latte HTTP — Benchmarks

Auto-generated benchmark results. To regenerate, run `./run-benchmarks.sh --update` in `benchmarks/`, or `./update-benchmarks.sh` to publish an earlier run. Methodology, scenario design, and per-vendor handler-implementation notes live in [`README.md`](README.md).

## Methodology in one paragraph

Each scenario runs against six servers — Latte (`self`), Jetty, Tomcat, Netty, Undertow (NIO/XNIO), and the JDK's built-in HttpServer (HTTP/1.1 scenarios only, as a zero-dependency baseline) — with identical wire-level load (same `wrk` or `h2load` invocation, same request shape). Numbers below are a single 30-second trial per scenario. Published runs use `--cooldown`, which waits before each server until the CPU is back near its starting temperature, to remove accumulated-thermal bias from sustained multi-vendor matrices. The `benchmarks/README.md` document describes what each scenario is designed to expose and which vendor handler-implementation asymmetries are deliberate.

## How to read these tables

- **RPS** is the headline throughput. Higher is better.
- **vs Latte http** column compares each vendor against Latte for that scenario.
- **Errors** column flags scenarios where a vendor's HTTP/2 implementation produced large wire-error counts — typically a benchmark-config issue on that vendor's side (Jetty's h2c numbers are persistently affected this way; the throughput reading is unreliable for that vendor regardless).
- Differences within ±10% across trials are within normal trial-to-trial noise. Treat anything tighter than that as a tie.

---

<!-- H1-BENCHMARK-START -->
### HTTP/1.1 (wrk)

#### Hello scenario (low concurrency, baseline)

| Server         | Requests/sec | Failures/sec | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|----------------|-------------:|-------------:|-----------------:|-----------------:|--------------:|
| Latte http     |      108,973 |            0 |              0.87 |              0.98 |        100.0% |
| Helidon        |      109,762 |            0 |              0.87 |              1.04 |        100.7% |
| JDK HttpServer |      111,094 |            0 |              0.85 |              1.15 |        101.9% |
| Jetty          |      106,468 |            0 |              0.90 |              1.01 |         97.7% |
| Netty          |      125,743 |            0 |              0.76 |              0.89 |        115.3% |
| Apache Tomcat  |      103,348 |            0 |              0.92 |              1.62 |         94.8% |
| Undertow       |      100,152 |            0 |              0.96 |              1.08 |         91.9% |

#### Under stress (1,000 concurrent connections)

| Server         | Requests/sec | Failures/sec | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|----------------|-------------:|-------------:|-----------------:|-----------------:|--------------:|
| Latte http     |      107,205 |           .8 |              9.25 |              9.99 |        100.0% |
| Helidon        |      103,217 |            0 |              9.63 |             10.29 |         96.2% |
| JDK HttpServer |       34,585 |      23023.6 |             17.66 |             62.34 |         32.2% |
| Jetty          |      102,038 |            0 |              9.74 |             10.81 |         95.1% |
| Netty          |      123,919 |            0 |              8.01 |              8.62 |        115.5% |
| Apache Tomcat  |       96,337 |            0 |             10.21 |             12.67 |         89.8% |
| Undertow       |       99,823 |            0 |              9.97 |             10.69 |         93.1% |

_JDK HttpServer (`com.sun.net.httpserver`) is included as a baseline since it ships with the JDK and requires no dependencies. However, as the stress test shows, it is not suitable for production workloads — it suffers significant failures under high concurrency._

_Benchmark performed 2026-12-22 on Darwin, arm64, 10 cores, Apple M4, 32GB RAM (MacBook Air)._
_OS: macOS 27.0.1._
_Java: openjdk version "25.0.5.1" 2026-11-17 LTS._
_Commit: 6ecca9b._
_Cooldown: each server started at or below 46.4 °C (self 46.3 °C, jdk-httpserver 45.2 °C after 49 s, jetty 45.6 °C after 33 s, netty 46.0 °C after 33 s, tomcat 46.4 °C after 17 s, helidon 45.2 °C after 17 s, undertow 45.6 °C after 33 s)._

To reproduce:
```bash
cd benchmarks
./run-benchmarks.sh --scenarios hello,high-concurrency
./update-benchmarks.sh
```
<!-- H1-BENCHMARK-END -->

---

<!-- H2-BENCHMARK-START -->
### HTTP/2 (h2load)

#### h2-hello (1 connection × 100 streams)

Baseline h2 throughput — single connection, many concurrent streams.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |      389,611 |      0 |              0.23 |              1.30 |        100.0% |
| Helidon       |      111,743 |      0 |              0.90 |              1.53 |         28.6% |
| Jetty         |      337,987 |      0 |              0.27 |              0.69 |         86.7% |
| Netty         |      288,853 |      0 |              0.34 |              0.73 |         74.1% |
| Apache Tomcat |       60,401 |      0 |              1.65 |              3.22 |         15.5% |
| Undertow      |       99,615 |     97 |              0.82 |              1.42 |         25.5% |

#### h2-high-stream-concurrency (10 conns × 100 streams)

Backend / proxy shape: many streams per connection. Netty's home field (event-loop demuxes inline).

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |      858,454 |      0 |              1.16 |              7.40 |        100.0% |
| Helidon       |      596,134 |      0 |              1.68 |             11.69 |         69.4% |
| Jetty         |      575,053 |      0 |              1.48 |              8.00 |         66.9% |
| Netty         |    1,309,157 |      0 |              0.73 |              2.08 |        152.5% |
| Apache Tomcat |      141,832 |      0 |              6.34 |             23.13 |         16.5% |
| Undertow      |      282,586 |      0 |              3.51 |              8.29 |         32.9% |

#### h2-high-connection-concurrency (500 conns × 2 streams)

Browser / CDN shape: same 1000 in-flight, but many sockets with few streams each.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |      132,436 |      0 |              7.48 |              9.51 |        100.0% |
| Helidon       |      184,588 |      0 |              4.95 |              8.10 |        139.3% |
| Jetty         |      175,125 |      0 |              4.47 |             22.46 |        132.2% |
| Netty         |      252,906 |      0 |              3.94 |              4.35 |        190.9% |
| Apache Tomcat |      117,827 |      0 |              8.06 |             22.63 |         88.9% |
| Undertow      |      135,643 |      0 |              7.21 |             11.40 |        102.4% |

#### h2-compute (CPU-bound, chained SHA-256)

Handler does ~500us–1ms of real CPU work per request. Protocol overhead becomes <20% of cost; all servers should converge near the CPU-bound ceiling.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |       30,684 |      0 |             32.52 |            134.41 |        100.0% |
| Helidon       |       29,812 |      0 |             33.53 |            145.91 |         97.1% |
| Jetty         |       30,782 |      0 |             32.21 |            265.23 |        100.3% |
| Netty         |       34,775 |      0 |             28.75 |             44.94 |        113.3% |
| Apache Tomcat |       28,660 |      0 |             34.76 |            213.34 |         93.4% |
| Undertow      |       32,324 |      0 |             30.93 |             42.80 |        105.3% |

#### h2-io (blocking-IO, Thread.sleep 10ms)

Simulates a downstream call. Worker-pool servers (Tomcat, Jetty) hit their default pool size as a hard ceiling; virtual-thread / event-loop servers don't.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |       63,247 |      0 |             15.72 |             19.97 |        100.0% |
| Helidon       |       60,796 |      0 |             16.17 |             20.08 |         96.1% |
| Jetty         |       13,940 |      0 |             71.58 |            104.96 |         22.0% |
| Netty         |       83,069 |      0 |             12.03 |             13.29 |        131.3% |
| Apache Tomcat |       15,158 |      0 |             65.87 |             72.86 |         23.9% |
| Undertow      |        6,516 |      0 |            153.04 |            164.60 |         10.3% |

#### h2-stream (128KB response, per-chunk flush)

Handler writes 16 × 8KB chunks with explicit flush() between. Tests honor-flush wire path — Latte/Jetty emit per-chunk DATA frames; Tomcat coalesces; Netty sends FullHttpResponse (no chunking).

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |       38,963 |      0 |             25.44 |             37.77 |        100.0% |
| Helidon       |       21,092 |      0 |             47.24 |             63.50 |         54.1% |
| Jetty         |       26,142 |      0 |             35.62 |             93.56 |         67.0% |
| Netty         |       36,967 |      0 |             26.94 |             58.39 |         94.8% |
| Apache Tomcat |          149 |      0 |             38.22 |            112.34 |           .3% |
| Undertow      |       18,114 |      0 |             55.13 |             68.57 |         46.4% |

#### h2-large-response (128KB response, one-shot)

Handler writes the body once; server chooses framing. Counterpart to h2-stream — the gap quantifies the cost of honoring per-chunk flush.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |       31,707 |      0 |             31.44 |             47.27 |        100.0% |
| Helidon       |       18,430 |      0 |             54.16 |             63.66 |         58.1% |
| Jetty         |       52,308 |      0 |             18.88 |             24.17 |        164.9% |
| Netty         |       36,290 |      0 |             27.41 |             57.03 |        114.4% |
| Apache Tomcat |        9,782 |     27 |             10.75 |              9.50 |         30.8% |
| Undertow      |       30,751 |      0 |             32.44 |             39.07 |         96.9% |

#### h2-tls-hello (TLS+ALPN, 1 connection × 100 streams)

Same shape as h2-hello but over TLS+ALPN.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |      377,349 |      0 |              0.24 |              0.79 |        100.0% |
| Helidon       |      106,749 |      0 |              0.94 |              1.31 |         28.2% |
| Jetty         |      270,778 |      0 |              0.34 |              0.80 |         71.7% |
| Netty         |      278,293 |      0 |              0.34 |              0.46 |         73.7% |
| Apache Tomcat |       45,317 |      0 |              2.20 |              3.83 |         12.0% |
| Undertow      |       96,875 |     99 |              0.87 |              1.24 |         25.6% |

#### h2-tls-high-stream-concurrency (TLS+ALPN, 10 conns × 100 streams)

Same shape as h2-high-stream-concurrency but over TLS+ALPN.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |      706,844 |      0 |              1.22 |              9.89 |        100.0% |
| Helidon       |      452,411 |      0 |              1.50 |              4.72 |         64.0% |
| Jetty         |      496,873 |      0 |              1.60 |              8.35 |         70.2% |
| Netty         |    1,345,093 |      0 |              0.71 |              1.75 |        190.2% |
| Apache Tomcat |       25,079 |      0 |              9.00 |             21.10 |          3.5% |
| Undertow      |      268,768 |      0 |              3.67 |              8.74 |         38.0% |

_TLS scenarios use a self-signed certificate at `benchmarks/certs/server.crt` (benchmark fixture only). All four servers terminate TLS and use ALPN to negotiate h2._

_JDK HttpServer does not support HTTP/2 and is excluded from h2 results._

_Benchmark performed 2026-12-22 on Darwin, arm64, 10 cores, Apple M4, 32GB RAM (MacBook Air)._
_OS: macOS 27.0.1._
_Java: openjdk version "25.0.5.1" 2026-11-17 LTS._
_Commit: 6ecca9b._
_Cooldown: each server started at or below 46.4 °C (self 46.3 °C, jdk-httpserver 45.2 °C after 49 s, jetty 45.6 °C after 33 s, netty 46.0 °C after 33 s, tomcat 46.4 °C after 17 s, helidon 45.2 °C after 17 s, undertow 45.6 °C after 33 s)._

To reproduce (requires `brew install nghttp2`):
```bash
cd benchmarks
./run-benchmarks.sh --scenarios h2-hello,h2-high-stream-concurrency,h2-high-connection-concurrency,h2-compute,h2-io,h2-stream,h2-large-response,h2-tls-hello,h2-tls-high-stream-concurrency
./update-benchmarks.sh
```
<!-- H2-BENCHMARK-END -->

---

## Architectural context

See [`docs/design/2026-05-05-HTTP2.md`](../docs/design/2026-05-05-HTTP2.md) for the dated performance-findings sections, including JFR-profile-driven CPU hotspot analysis and the current Plan F item proposing writer-thread batching for h2 DATA emission.
