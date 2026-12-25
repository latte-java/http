# Latte HTTP — Benchmarks

Auto-generated benchmark results. To regenerate, run `./run-benchmarks.sh --update` in `benchmarks/`, or `./update-benchmarks.sh` to publish an earlier run. Methodology, scenario design, and per-vendor handler-implementation notes live in [`README.md`](README.md).

## Methodology in one paragraph

Each scenario runs against six servers — Latte (`self`), Jetty, Tomcat, Netty, Undertow (NIO/XNIO), and the JDK's built-in HttpServer (HTTP/1.1 scenarios only, as a zero-dependency baseline) — with identical wire-level load (same `wrk` or `h2load` invocation, same request shape). Each trial runs for 30 seconds. Each section ends with its run conditions, which say how many trials a row is the median of and whether the run cooled down, and the command that reproduces it. `--cooldown` lets the CPU cool before each server, to remove accumulated-thermal bias from sustained multi-vendor matrices; use it for any run you compare or publish. The `benchmarks/README.md` document describes what each scenario is designed to expose and which vendor handler-implementation asymmetries are deliberate.

## How to read these tables

- **Requests/sec** is the headline throughput. Higher is better. Rows are ranked by it, best first, and **#** is the rank.
- **vs leader** column is each server's requests/sec as a percentage of the fastest server in that scenario.
- **vs Latte http** column is each server's requests/sec as a percentage of Latte's in that scenario.
- **Errors** column flags scenarios where a vendor's HTTP/2 implementation produced large wire-error counts — typically a benchmark-config issue on that vendor's side (Jetty's h2c numbers are persistently affected this way; the throughput reading is unreliable for that vendor regardless).
- Differences within ±10% across trials are within normal trial-to-trial noise. Treat anything tighter than that as a tie.

---

<!-- H1-BENCHMARK-START -->
### HTTP/1.1 (wrk)

#### Hello scenario (low concurrency, baseline)

| # | Server         | Requests/sec | Failures/sec | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|----------------|-------------:|-------------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Netty          |    1,171,695 |            0 |             0.09 |             0.79 |   100.0 % |       116.8 % |
| 2 | Helidon        |    1,070,976 |            0 |             0.10 |             0.58 |    91.4 % |       106.7 % |
| 3 | Latte http     |    1,003,432 |            0 |             0.12 |             0.88 |    85.6 % |       100.0 % |
| 4 | Jetty          |      953,243 |            0 |             0.11 |             0.56 |    81.4 % |        95.0 % |
| 5 | Apache Tomcat  |      320,481 |            0 |             0.31 |             1.01 |    27.4 % |        31.9 % |
| 6 | Undertow       |      241,090 |            0 |             0.51 |             2.24 |    20.6 % |        24.0 % |
| 7 | JDK HttpServer |      222,529 |            0 |             0.43 |             0.72 |    19.0 % |        22.2 % |

#### Under stress (1,000 concurrent connections)

| # | Server         | Requests/sec | Failures/sec | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|----------------|-------------:|-------------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Helidon        |    1,266,000 |            0 |             0.50 |             1.52 |   100.0 % |       102.0 % |
| 2 | Latte http     |    1,241,413 |            0 |             0.53 |             1.72 |    98.1 % |       100.0 % |
| 3 | Netty          |    1,191,792 |            0 |             0.50 |             1.12 |    94.1 % |        96.0 % |
| 4 | Jetty          |    1,116,681 |            0 |             1.12 |             6.27 |    88.2 % |        90.0 % |
| 5 | Undertow       |      293,830 |            0 |             3.79 |            13.79 |    23.2 % |        23.7 % |
| 6 | Apache Tomcat  |      283,461 |            0 |             3.50 |             4.28 |    22.4 % |        22.8 % |
| 7 | JDK HttpServer |      159,299 |        851.7 |            24.84 |           246.26 |    12.6 % |        12.8 % |

_JDK HttpServer (`com.sun.net.httpserver`) is included as a baseline since it ships with the JDK and requires no dependencies. However, as the stress test shows, it is not suitable for production workloads — it suffers significant failures under high concurrency._

#### Run conditions

| Setting | Value |
|:--|:--|
| Date | 2026-12-23 |
| Machine | c6g.metal, Neoverse-N1, 64 cores, 125 GB RAM |
| OS | Ubuntu 24.04.5 LTS (aarch64) |
| Java | openjdk version "25.0.5.1" 2026-11-17 LTS |
| Versions | not recorded |
| Settings | 30s per scenario, median of 3 trials |
| Cooldown | off |
| Commit | 8ff9800 |

##### Benchmark command

The original command was not recorded. This example uses the available run settings.

```bash
cd benchmarks
./run-benchmarks.sh --trials 3
./update-benchmarks.sh
```

This run had no cooldown, so run order may have affected the results. Add `--cooldown` when you rerun it.
<!-- H1-BENCHMARK-END -->

---

<!-- H2-BENCHMARK-START -->
### HTTP/2 (h2load)

#### h2-hello (1 connection × 100 streams)

Baseline h2 throughput — single connection, many concurrent streams.

| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Jetty         |      250,185 |      0 |             0.36 |             0.47 |   100.0 % |       119.2 % |
| 2 | Latte http    |      209,913 |      0 |             0.46 |             0.62 |    83.9 % |       100.0 % |
| 3 | Netty         |       73,793 |      0 |             1.29 |             1.43 |    29.5 % |        35.2 % |
| 4 | Helidon       |       56,346 |      0 |             1.76 |             2.03 |    22.5 % |        26.8 % |
| 5 | Undertow      |       36,641 |      0 |             2.72 |             3.09 |    14.6 % |        17.5 % |
| 6 | Apache Tomcat |       23,430 |      0 |             4.26 |             5.89 |     9.4 % |        11.2 % |

#### h2-high-stream-concurrency (10 conns × 100 streams)

Backend / proxy shape: many streams per connection. Netty's home field (event-loop demuxes inline).

| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Jetty         |    1,541,922 |      0 |             0.53 |             1.72 |   100.0 % |       223.9 % |
| 2 | Netty         |      704,470 |      0 |             1.32 |             1.45 |    45.7 % |       102.3 % |
| 3 | Latte http    |      688,782 |      0 |             1.36 |             3.72 |    44.7 % |       100.0 % |
| 4 | Helidon       |      413,989 |      0 |             2.40 |             5.92 |    26.8 % |        60.1 % |
| 5 | Undertow      |      305,019 |      0 |             3.22 |            25.16 |    19.8 % |        44.3 % |
| 6 | Apache Tomcat |      234,011 |      0 |             4.29 |             6.96 |    15.2 % |        34.0 % |

#### h2-high-connection-concurrency (500 conns × 2 streams)

Browser / CDN shape: same 1000 in-flight, but many sockets with few streams each.

| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Netty         |      511,022 |      0 |             0.99 |             1.17 |   100.0 % |       153.7 % |
| 2 | Jetty         |      407,220 |      0 |             1.24 |             1.34 |    79.7 % |       122.5 % |
| 3 | Latte http    |      332,455 |      0 |             1.51 |             1.77 |    65.1 % |       100.0 % |
| 4 | Apache Tomcat |      291,786 |      0 |             2.46 |             9.05 |    57.1 % |        87.8 % |
| 5 | Undertow      |      220,175 |      0 |             4.50 |            15.29 |    43.1 % |        66.2 % |
| 6 | Helidon       |       24,349 |      0 |            40.93 |            41.98 |     4.8 % |         7.3 % |

#### h2-compute (CPU-bound, chained SHA-256)

Handler does ~500us–1ms of real CPU work per request. Protocol overhead becomes <20% of cost; all servers should converge near the CPU-bound ceiling.

| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Helidon       |      122,839 |      0 |             8.07 |            24.69 |   100.0 % |       101.9 % |
| 2 | Latte http    |      120,552 |      0 |             8.18 |            27.22 |    98.1 % |       100.0 % |
| 3 | Jetty         |      114,041 |      0 |             8.61 |            25.06 |    92.8 % |        94.6 % |
| 4 | Undertow      |      111,208 |      0 |             8.86 |            41.08 |    90.5 % |        92.2 % |
| 5 | Apache Tomcat |       90,711 |      0 |            10.98 |            22.20 |    73.8 % |        75.2 % |
| 6 | Netty         |       20,282 |      0 |            49.19 |            50.39 |    16.5 % |        16.8 % |

#### h2-io (blocking-IO, Thread.sleep 10ms)

Simulates a downstream call. Worker-pool servers (Tomcat, Jetty) hit their default pool size as a hard ceiling; virtual-thread / event-loop servers don't.

| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Latte http    |       98,266 |      0 |            10.15 |            10.33 |   100.0 % |       100.0 % |
| 2 | Helidon       |       94,665 |      0 |            10.55 |            17.41 |    96.3 % |        96.3 % |
| 3 | Netty         |       84,230 |      0 |            11.87 |            12.71 |    85.7 % |        85.7 % |
| 4 | Undertow      |       50,540 |      0 |            19.76 |            20.45 |    51.4 % |        51.4 % |
| 5 | Apache Tomcat |       19,713 |      0 |            50.68 |            50.80 |    20.1 % |        20.1 % |
| 6 | Jetty         |       15,846 |      0 |            17.02 |            10.17 |    16.1 % |        16.1 % |

#### h2-stream (128KB response, per-chunk flush)

Handler writes 16 × 8KB chunks with explicit flush() between. Tests honor-flush wire path — Latte/Jetty emit per-chunk DATA frames; Tomcat coalesces; Netty sends FullHttpResponse (no chunking).

| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Latte http    |      101,828 |      0 |             7.80 |            14.77 |   100.0 % |       100.0 % |
| 2 | Jetty         |       64,362 |      0 |            15.39 |           310.88 |    63.2 % |        63.2 % |
| 3 | Helidon       |       38,074 |      0 |            26.24 |            28.44 |    37.4 % |        37.4 % |
| 4 | Apache Tomcat |       27,891 |      0 |            35.83 |            38.78 |    27.4 % |        27.4 % |
| 5 | Netty         |       26,198 |      0 |            38.09 |            68.01 |    25.7 % |        25.7 % |
| 6 | Undertow      |       23,194 |      0 |            43.06 |           261.24 |    22.8 % |        22.8 % |

#### h2-large-response (128KB response, one-shot)

Handler writes the body once; server chooses framing. Counterpart to h2-stream — the gap quantifies the cost of honoring per-chunk flush.

| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Latte http    |       90,705 |      0 |             8.68 |            14.61 |   100.0 % |       100.0 % |
| 2 | Jetty         |       79,911 |      0 |            12.18 |            13.14 |    88.1 % |        88.1 % |
| 3 | Helidon       |       49,454 |      0 |            20.22 |            23.86 |    54.5 % |        54.5 % |
| 4 | Undertow      |       35,480 |      0 |            29.08 |           130.70 |    39.1 % |        39.1 % |
| 5 | Apache Tomcat |       28,775 |      0 |            34.73 |            37.61 |    31.7 % |        31.7 % |
| 6 | Netty         |       26,085 |      0 |            38.26 |            65.22 |    28.8 % |        28.8 % |

#### h2-tls-hello (TLS+ALPN, 1 connection × 100 streams)

Same shape as h2-hello but over TLS+ALPN.

| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Latte http    |      167,071 |      0 |             0.43 |             0.86 |   100.0 % |       100.0 % |
| 2 | Netty         |       72,887 |      0 |             1.31 |             1.41 |    43.6 % |        43.6 % |
| 3 | Jetty         |       51,108 |      0 |             1.97 |             3.74 |    30.6 % |        30.6 % |
| 4 | Undertow      |       30,299 |      0 |             3.28 |             3.83 |    18.1 % |        18.1 % |
| 5 | Apache Tomcat |       17,072 |      0 |             5.85 |             7.44 |    10.2 % |        10.2 % |
| 6 | Helidon       |        3,332 |      0 |            29.64 |            42.39 |     2.0 % |         2.0 % |

#### h2-tls-high-stream-concurrency (TLS+ALPN, 10 conns × 100 streams)

Same shape as h2-high-stream-concurrency but over TLS+ALPN.

| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Jetty         |    1,211,689 |      0 |             0.64 |             1.76 |   100.0 % |       160.8 % |
| 2 | Latte http    |      753,616 |      0 |             0.71 |             1.57 |    62.2 % |       100.0 % |
| 3 | Netty         |      711,863 |      0 |             1.33 |             1.46 |    58.7 % |        94.5 % |
| 4 | Undertow      |      287,294 |      0 |             3.31 |             4.03 |    23.7 % |        38.1 % |
| 5 | Helidon       |      254,235 |      0 |             2.48 |             5.89 |    21.0 % |        33.7 % |
| 6 | Apache Tomcat |      190,090 |      0 |             4.46 |             7.96 |    15.7 % |        25.2 % |

_TLS scenarios use a self-signed certificate at `benchmarks/certs/server.crt` (benchmark fixture only). All four servers terminate TLS and use ALPN to negotiate h2._

_JDK HttpServer does not support HTTP/2 and is excluded from h2 results._

HTTP/2 requires `nghttp2`.

#### Run conditions

| Setting | Value |
|:--|:--|
| Date | 2026-12-23 |
| Machine | c6g.metal, Neoverse-N1, 64 cores, 125 GB RAM |
| OS | Ubuntu 24.04.5 LTS (aarch64) |
| Java | openjdk version "25.0.5.1" 2026-11-17 LTS |
| Versions | not recorded |
| Settings | 30s per scenario, median of 3 trials |
| Cooldown | off |
| Commit | 8ff9800 |

##### Benchmark command

The original command was not recorded. This example uses the available run settings.

```bash
cd benchmarks
./run-benchmarks.sh --trials 3
./update-benchmarks.sh
```

This run had no cooldown, so run order may have affected the results. Add `--cooldown` when you rerun it.
<!-- H2-BENCHMARK-END -->

---

## Architectural context

See [`docs/design/2026-05-05-HTTP2.md`](../docs/design/2026-05-05-HTTP2.md) for the dated performance-findings sections, including JFR-profile-driven CPU hotspot analysis and the current Plan F item proposing writer-thread batching for h2 DATA emission.
