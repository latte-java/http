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
| Latte http     |       91,532 |            0 |              1.31 |             10.20 |        100.0% |
| JDK HttpServer |      109,307 |            0 |              0.87 |              1.38 |        119.4% |
| Jetty          |      105,877 |            0 |              0.91 |              1.20 |        115.6% |
| Netty          |      118,995 |            0 |              0.82 |              1.36 |        130.0% |
| Apache Tomcat  |       94,388 |            0 |              1.07 |              3.91 |        103.1% |
| Undertow       |      101,933 |            0 |              0.95 |              1.50 |        111.3% |

#### Under stress (1,000 concurrent connections)

| Server         | Requests/sec | Failures/sec | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|----------------|-------------:|-------------:|-----------------:|-----------------:|--------------:|
| Latte http     |      104,884 |            0 |              9.49 |             11.83 |        100.0% |
| JDK HttpServer |       30,173 |      20182.1 |             20.29 |             69.24 |         28.7% |
| Jetty          |       88,202 |            0 |             11.42 |             14.63 |         84.0% |
| Netty          |      104,136 |            0 |              9.63 |             14.12 |         99.2% |
| Apache Tomcat  |       71,407 |            0 |             13.74 |             20.35 |         68.0% |
| Undertow       |       87,708 |            0 |             11.36 |             12.98 |         83.6% |

_JDK HttpServer (`com.sun.net.httpserver`) is included as a baseline since it ships with the JDK and requires no dependencies. However, as the stress test shows, it is not suitable for production workloads — it suffers significant failures under high concurrency._

_Benchmark performed 2026-12-16 on Darwin, arm64, 10 cores, Apple M4, 24GB RAM (MacBook Air)._
_OS: macOS 27.2.1._
_Java: openjdk version "25.0.4" 2026-07-21 LTS._
_Latte http: 0.4.0._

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
| Latte http    |      360,190 |      0 |              0.25 |              1.32 |        100.0% |
| Jetty         |        8,715 | 7463632 |              0.36 |              0.98 |          2.4% |
| Netty         |      263,167 |      0 |              0.39 |              1.11 |         73.0% |
| Apache Tomcat |       35,175 |      0 |              2.85 |              5.59 |          9.7% |
| Undertow      |       93,976 |      0 |              1.08 |              2.33 |         26.0% |

#### h2-high-stream-concurrency (10 conns × 100 streams)

Backend / proxy shape: many streams per connection. Netty's home field (event-loop demuxes inline).

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |      689,855 |      0 |              1.44 |             12.52 |        100.0% |
| Jetty         |       68,567 | 9574561 |              2.79 |             30.34 |          9.9% |
| Netty         |      788,257 |      0 |              1.16 |              4.18 |        114.2% |
| Apache Tomcat |       87,255 |      0 |             10.23 |             73.50 |         12.6% |
| Undertow      |      230,212 |      0 |              4.40 |              8.97 |         33.3% |

#### h2-high-connection-concurrency (500 conns × 2 streams)

Browser / CDN shape: same 1000 in-flight, but many sockets with few streams each.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |      118,591 |      0 |              8.31 |             11.68 |        100.0% |
| Jetty         |      116,824 | 339640 |              6.33 |             45.59 |         98.5% |
| Netty         |      194,185 |      0 |              4.16 |              7.69 |        163.7% |
| Apache Tomcat |       68,460 |      0 |             13.57 |             76.93 |         57.7% |
| Undertow      |      107,206 |      0 |              9.03 |             17.60 |         90.3% |

#### h2-compute (CPU-bound, chained SHA-256)

Handler does ~500us–1ms of real CPU work per request. Protocol overhead becomes <20% of cost; all servers should converge near the CPU-bound ceiling.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |       29,395 |      0 |             33.98 |            137.33 |        100.0% |
| Jetty         |       14,289 | 232244 |             34.76 |            203.88 |         48.6% |
| Netty         |       20,292 |      0 |             49.17 |             86.74 |         69.0% |
| Apache Tomcat |       17,490 |      0 |             56.82 |            356.04 |         59.4% |
| Undertow      |       19,440 |      0 |             51.34 |            110.27 |         66.1% |

#### h2-io (blocking-IO, Thread.sleep 10ms)

Simulates a downstream call. Worker-pool servers (Tomcat, Jetty) hit their default pool size as a hard ceiling; virtual-thread / event-loop servers don't.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |       73,772 |      0 |             13.35 |             17.20 |        100.0% |
| Jetty         |       12,557 |  87498 |             63.55 |            248.43 |         17.0% |
| Netty         |       80,151 |      0 |             12.48 |             20.13 |        108.6% |
| Apache Tomcat |       17,068 |      0 |             58.52 |             63.05 |         23.1% |
| Undertow      |        6,715 |      0 |            148.53 |            175.81 |          9.1% |

#### h2-stream (128KB response, per-chunk flush)

Handler writes 16 × 8KB chunks with explicit flush() between. Tests honor-flush wire path — Latte/Jetty emit per-chunk DATA frames; Tomcat coalesces; Netty sends FullHttpResponse (no chunking).

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |       38,560 |      0 |             24.81 |             91.57 |        100.0% |
| Jetty         |       11,691 | 6006756 |              5.18 |             51.19 |         30.3% |
| Netty         |       18,718 |      0 |             53.25 |            133.14 |         48.5% |
| Apache Tomcat |          281 |      0 |             41.36 |            112.27 |           .7% |
| Undertow      |       14,213 |      0 |             70.25 |            130.55 |         36.8% |

#### h2-large-response (128KB response, one-shot)

Handler writes the body once; server chooses framing. Counterpart to h2-stream — the gap quantifies the cost of honoring per-chunk flush.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |       30,538 |      0 |             32.37 |            104.85 |        100.0% |
| Jetty         |       11,504 | 12151022 |              3.46 |             36.44 |         37.6% |
| Netty         |       19,129 |      0 |             52.12 |            123.13 |         62.6% |
| Apache Tomcat |       14,149 |      0 |             33.86 |             68.55 |         46.3% |
| Undertow      |       17,404 |      0 |             57.32 |            146.17 |         56.9% |

#### h2-tls-hello (TLS+ALPN, 1 connection × 100 streams)

Same shape as h2-hello but over TLS+ALPN.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |      309,521 |      0 |              0.30 |              1.23 |        100.0% |
| Jetty         |       10,369 | 3549788 |              0.83 |              2.30 |          3.3% |
| Netty         |      236,087 |      0 |              0.41 |              1.11 |         76.2% |
| Apache Tomcat |       30,395 |      0 |              3.27 |              6.27 |          9.8% |
| Undertow      |       73,589 |      0 |              1.36 |              3.60 |         23.7% |

#### h2-tls-high-stream-concurrency (TLS+ALPN, 10 conns × 100 streams)

Same shape as h2-high-stream-concurrency but over TLS+ALPN.

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |      601,824 |      0 |              1.44 |             14.07 |        100.0% |
| Jetty         |       62,840 | 9129162 |              2.98 |             33.81 |         10.4% |
| Netty         |      683,727 |      0 |              1.42 |              6.57 |        113.6% |
| Apache Tomcat |       28,097 |      0 |             11.24 |             44.45 |          4.6% |
| Undertow      |      154,458 |      0 |              6.30 |             19.63 |         25.6% |

_TLS scenarios use a self-signed certificate at `benchmarks/certs/server.crt` (benchmark fixture only). All four servers terminate TLS and use ALPN to negotiate h2._

_JDK HttpServer does not support HTTP/2 and is excluded from h2 results._

_Benchmark performed 2026-12-16 on Darwin, arm64, 10 cores, Apple M4, 24GB RAM (MacBook Air)._
_OS: macOS 27.2.1._
_Java: openjdk version "25.0.4" 2026-07-21 LTS._
_Latte http: 0.4.0._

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
