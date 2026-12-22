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

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |      389,611 |      0 |              0.23 |              1.30 |        100.0% |
| Helidon       |      111,743 |      0 |              0.90 |              1.53 |         28.6% |
| Jetty         |      337,987 |      0 |              0.27 |              0.69 |         86.7% |
| Netty         |      288,853 |      0 |              0.34 |              0.73 |         74.1% |
| Apache Tomcat |       60,401 |      0 |              1.65 |              3.22 |         15.5% |
| Undertow      |       99,615 |     97 |              0.82 |              1.42 |         25.5% |

**Headline scenario: `h2-io`** (handler does `Thread.sleep(10ms)` per request, 10 conns × 100 streams = 1000 in-flight)

| Server        | Requests/sec | Errors | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|---------------|-------------:|-------:|-----------------:|-----------------:|--------------:|
| Latte http    |       63,247 |      0 |             15.72 |             19.97 |        100.0% |
| Helidon       |       60,796 |      0 |             16.17 |             20.08 |         96.1% |
| Jetty         |       13,940 |      0 |             71.58 |            104.96 |         22.0% |
| Netty         |       83,069 |      0 |             12.03 |             13.29 |        131.3% |
| Apache Tomcat |       15,158 |      0 |             65.87 |             72.86 |         23.9% |
| Undertow      |        6,516 |      0 |            153.04 |            164.60 |         10.3% |

**HTTP/1.1 scenario: `baseline`** (`wrk`, `GET /`, 12 threads × 100 connections, plain HTTP)

| Server         | Requests/sec | Failures/sec | Avg latency (ms) | P99 latency (ms) | vs Latte http |
|----------------|-------------:|-------------:|-----------------:|-----------------:|--------------:|
| Latte http     |      109,228 |            0 |              0.87 |              1.00 |        100.0% |
| Helidon        |      111,066 |            0 |              0.86 |              0.98 |        101.6% |
| JDK HttpServer |      112,652 |            0 |              0.85 |              1.21 |        103.1% |
| Jetty          |      106,163 |            0 |              1.15 |              3.29 |         97.1% |
| Netty          |      128,421 |            0 |              0.76 |              0.93 |        117.5% |
| Apache Tomcat  |      103,912 |            0 |              0.91 |              1.63 |         95.1% |
| Undertow       |      103,869 |            0 |              0.93 |              1.08 |         95.0% |

**See [benchmarks/BENCHMARKS.md](benchmarks/BENCHMARKS.md)** for every scenario across all six servers — including HTTP/1, CPU-bound, multiplexed stream concurrency, browser-shape connection concurrency, large-response throughput, and per-scenario rationale on what each scenario was designed to expose.

_Benchmark performed 2026-12-22 on Darwin, arm64, 10 cores, Apple M4, 32GB RAM (MacBook Air)._
_OS: macOS 27.0.1._
_Java: openjdk version "25.0.5.1" 2026-11-17 LTS._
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
