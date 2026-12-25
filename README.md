## Java HTTP client and server ![semver 2.0.0 compliant](http://img.shields.io/badge/semver-2.0.0-brightgreen.svg?style=flat-square) [![test](https://github.com/latte-java/http/actions/workflows/test.yml/badge.svg?branch=main)](https://github.com/latte-java/http/actions/workflows/test.yml)

### Latest versions

* Latest stable version: `0.4.2`

The goal of this project is to build a full-featured HTTP server and client in plain Java without the use of any libraries. The server supports HTTP/1.1 and HTTP/2 (h2 over TLS via ALPN, and h2c with prior knowledge). The client and server will use Project Loom virtual threads and blocking I/O so that the Java VM will handle all the context switching between virtual threads as they block on I/O.

For more information about Project Loom and virtual threads, please review the following link.
* https://blogs.oracle.com/javamagazine/post/java-virtual-threads


## FusionAuth's HTTP server

This library is a fork of FusionAuth's java-http library. Brian Pontarelli and Daniel DeGroff wrote that library while working on FusionAuth. When Brian and Daniel started the Latte Project, they decided it was simplest to simply copy the code from the FusionAuth library and continue on with it.

## Project Goals

- Very fast
- Easy to make a simple web server like you can in Node.js
- No dependencies
- To not boil the ocean. This is a purpose-built HTTP server that probably won't do everything

## Installation

If you are using Latte, you can add this to your build file:

```groovy
dependency(id: "org.lattejava:http:0.4.2")
```

For Maven projects, add this dependency to `pom.xml`:

```xml
<dependency>
  <groupId>org.lattejava</groupId>
  <artifactId>http</artifactId>
  <version>0.4.2</version>
</dependency>
```

This library requires Java 25 or newer.

## Examples Usages:

Creating a server is simple:

```java
import org.lattejava.http.server.HTTPListenerConfiguration;
import org.lattejava.http.server.HTTPServer;
import org.lattejava.http.server.HTTPHandler;

public class Example {
  public static void main(String... args) {
    HTTPHandler handler = (req, res) -> {
      // Handler code goes here
    };

    HTTPServer server = new HTTPServer().withHandler(handler)
                                        .withListener(new HTTPListenerConfiguration(4242));
    server.start();
    // Use server
    server.close();
  }
}
```

Since the `HTTPServer` class implements `java.io.Closeable`, you can also use a try-resource block like this:

```java
import org.lattejava.http.server.HTTPListenerConfiguration;
import org.lattejava.http.server.HTTPServer;
import org.lattejava.http.server.HTTPHandler;

public class Example {
  public static void main(String... args) {
    HTTPHandler handler = (req, res) -> {
      // Handler code goes here
    };

    try (HTTPServer server = new HTTPServer().withHandler(handler)
                                             .withListener(new HTTPListenerConfiguration(4242))) {
      server.start();
      // When this block exits, the server will be shutdown
    }
  }
}
```

You can also set various options on the server using the `with` methods on the class like this:

```java
import java.time.Duration;

import org.lattejava.http.server.HTTPListenerConfiguration;
import org.lattejava.http.server.HTTPServer;
import org.lattejava.http.server.HTTPHandler;

public class Example {
  public static void main(String... args) {
    HTTPHandler handler = (req, res) -> {
      // Handler code goes here
    };

    HTTPServer server = new HTTPServer().withHandler(handler)
                                        .withShutdownDuration(Duration.ofSeconds(10L))
                                        .withListener(new HTTPListenerConfiguration(4242));
    server.start();
    // Use server
    server.close();
  }
}
```

### TLS

The HTTP server implements TLS using the JDK's `SSLSocket`. The enabled protocol versions are the JDK's defaults, which are TLS `1.2` and `1.3` on Java 25. To enable TLS for your server, you need to create an `HTTPListenerConfiguration` that includes a certificate and private key. Most production use-cases will use a proxy such as Apache, Nginx, ALBs, etc. In development, it is recommended that you set up self-signed certificates and load those into the HTTP server.

To set up self-signed certificates on macOS, you can use the program `mkcert` with the following example. 

```shell
brew install mkcert
mkcert -install
mkdir -p ~/dev/certificates
mkcert -cert-file ~/dev/certificates/example.org.pem -key-file ~/dev/certificates/example.org.key example.org
```

Note, if you are using Linux, once you install `mkcert` the instructions should be the same.

In production environments, your certificate will likely be signed by one or more intermediate Certificate Authorities. In addition to the server certificate, ensure that all intermediate CA certificates in the chain are included in your pem file.

Now you can load these into the HTTP server like this:

```java
import java.nio.file.Files;
import java.nio.file.Paths;

import org.lattejava.http.server.HTTPHandler;
import org.lattejava.http.server.HTTPListenerConfiguration;
import org.lattejava.http.server.HTTPServer;

public class Example {
  private static String certificate;

  private static String privateKey;

  public static void main(String[] args) throws Exception {
    String homeDir = System.getProperty("user.home");
    certificate = Files.readString(Paths.get(homeDir + "/dev/certificates/example.org.pem"));
    privateKey = Files.readString(Paths.get(homeDir + "/dev/certificates/example.org.key"));

    HTTPHandler handler = (req, res) -> {
      // Handler code goes here
    };

    HTTPServer server = new HTTPServer().withHandler(handler)
                                        .withListener(new HTTPListenerConfiguration(4242, certificate, privateKey));
    server.start();
    // Use server
    server.close();
  }
}
```

And finally, you'll need to add the domain name to your hosts file to ensure that the SNI lookup handles the certificate correctly. For this example, you would use this entry in the `/etc/hosts` file:

```text
127.0.0.1 example.org
```

Then you can open `https://example.org` in a browser or call it using an HTTP client (i.e. Insomnia, Postman, etc or in code).

## Performance

A key purpose for this project is to obtain screaming performance. Here are benchmark results comparing Latte's `http` against other Java HTTP servers.

These benchmarks ensure `http` stays near the top in raw throughput, and we'll be working on claiming the top position -- even if only for bragging rights, since in practice your database and application code will be the bottleneck long before the HTTP server.

All servers implement the same request handler that reads the request body and returns a `200`.

<!-- README:PERFORMANCE:START -->
On HTTP/2, Latte HTTP and Netty are the two fastest servers in every scenario. Latte leads on single-connection throughput, with and without TLS, and on CPU-bound handlers, streaming and large responses. Netty leads when many streams or connections are multiplexed. In the **blocking-IO scenario**, which simulates a handler waiting on a database, cache, or downstream HTTP call — the most common shape for real web apps — the two are close, and both are several times faster than the worker-pool servers (Tomcat, Jetty, Undertow), which are bottlenecked by their default thread-pool size. On HTTP/1.1 the servers are closer together: Latte leads under high concurrency and mixed load and trails on simple requests.

**HTTP/2 scenario: `h2-hello`** (baseline h2 throughput — 1 connection × 100 concurrent streams)

| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Jetty         |      250,185 |      0 |             0.36 |             0.47 |   100.0 % |       119.2 % |
| 2 | Latte http    |      209,913 |      0 |             0.46 |             0.62 |    83.9 % |       100.0 % |
| 3 | Netty         |       73,793 |      0 |             1.29 |             1.43 |    29.5 % |        35.2 % |
| 4 | Helidon       |       56,346 |      0 |             1.76 |             2.03 |    22.5 % |        26.8 % |
| 5 | Undertow      |       36,641 |      0 |             2.72 |             3.09 |    14.6 % |        17.5 % |
| 6 | Apache Tomcat |       23,430 |      0 |             4.26 |             5.89 |     9.4 % |        11.2 % |

**Headline scenario: `h2-io`** (handler does `Thread.sleep(10ms)` per request, 10 conns × 100 streams = 1000 in-flight)

| # | Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|---------------|-------------:|-------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Latte http    |       98,266 |      0 |            10.15 |            10.33 |   100.0 % |       100.0 % |
| 2 | Helidon       |       94,665 |      0 |            10.55 |            17.41 |    96.3 % |        96.3 % |
| 3 | Netty         |       84,230 |      0 |            11.87 |            12.71 |    85.7 % |        85.7 % |
| 4 | Undertow      |       50,540 |      0 |            19.76 |            20.45 |    51.4 % |        51.4 % |
| 5 | Apache Tomcat |       19,713 |      0 |            50.68 |            50.80 |    20.1 % |        20.1 % |
| 6 | Jetty         |       15,846 |      0 |            17.02 |            10.17 |    16.1 % |        16.1 % |

**HTTP/1.1 scenario: `hello`** (`wrk`, `GET /hello`, 12 threads × 100 connections, plain HTTP)

| # | Server         | Requests/sec | Failures/sec | Avg latency (ms) | P99 latency (ms) | vs leader | vs Latte http |
|--:|----------------|-------------:|-------------:|-----------------:|-----------------:|----------:|--------------:|
| 1 | Netty          |    1,171,695 |            0 |             0.09 |             0.79 |   100.0 % |       116.8 % |
| 2 | Helidon        |    1,070,976 |            0 |             0.10 |             0.58 |    91.4 % |       106.7 % |
| 3 | Latte http     |    1,003,432 |            0 |             0.12 |             0.88 |    85.6 % |       100.0 % |
| 4 | Jetty          |      953,243 |            0 |             0.11 |             0.56 |    81.4 % |        95.0 % |
| 5 | Apache Tomcat  |      320,481 |            0 |             0.31 |             1.01 |    27.4 % |        31.9 % |
| 6 | Undertow       |      241,090 |            0 |             0.51 |             2.24 |    20.6 % |        24.0 % |
| 7 | JDK HttpServer |      222,529 |            0 |             0.43 |             0.72 |    19.0 % |        22.2 % |

**See [benchmarks/BENCHMARKS.md](benchmarks/BENCHMARKS.md)** for every scenario across all six servers — including HTTP/1, CPU-bound, multiplexed stream concurrency, browser-shape connection concurrency, large-response throughput, and per-scenario rationale on what each scenario was designed to expose.

_Benchmark performed 2026-12-23 on c6g.metal, Neoverse-N1, 64 cores, 125 GB RAM._
_OS: Ubuntu 24.04.5 LTS (aarch64)._
_Java: openjdk version "25.0.5.1" 2026-11-17 LTS._
_Versions: not recorded._
_Cooldown: off._

The original command was not recorded. This example uses the available run settings.

```bash
cd benchmarks
./run-benchmarks.sh --trials 3
./update-benchmarks.sh
```

This run had no cooldown, so run order may have affected the results. Add `--cooldown` when you rerun it.
<!-- README:PERFORMANCE:END -->

See [benchmarks/README.md](benchmarks/README.md) for full usage and options.

## Protocol support

Detailed conformance status lives in the per-version spec docs:

- [HTTP/1.1](docs/design/2026-04-27-HTTP1.1.md) — implemented
- [HTTP/2](docs/design/2026-05-05-HTTP2.md) — implemented (RFC 9113, HPACK, h2c, ALPN, gRPC)
- [HTTP/3](docs/design/2026-05-09-HTTP3.md) — out of scope until JDK QUIC API

The HTTP client is not yet implemented.

## FAQ

### Why virtual threads and not NIO?

Let's face it, NIO is insanely complex to write and maintain. The first three versions of FusionAuth's `java-http` (the library this project is based on) used NIO with non-blocking selectors. We encountered a ton bugs, performance issues, etc. If you compare the `0.3-maintenance` branch with `main` of that project, you'll quickly see that switching to virtual threads and standard blocking I/O made our code **MUCH** simpler. 

Therefore, when we moved the HTTP server out of FusionAuth and into The Latte Project, we just continued along the path with virtual threads.

## Helping out

We are looking for Java developers that are interested in helping us build the client and server. If you know a ton about networks and protocols and love writing clean, high-performance Java, contact us via GitHub.

## Building with Latte

**Note:** This project uses the Latte CLI tool. The Latte Project website has detailed instructions on installing and using Latte:

https://lattejava.org
