# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Project Overview

Zero-dependency HTTP server library for Java 25+ using virtual threads and blocking I/O (not NIO). Forked from FusionAuth's java-http. The HTTP client is not yet implemented.

## Documentation

- `docs/design/` — all design documents and specs (filenames prefixed with `YYYY-MM-DD-` creation date). The exceptions are `HTTP1.1.md`, `HTTP2.md` and `HTTP3.md`: undated, always-current conformance references to update whenever protocol behavior changes
- `docs/implementation/` — all implementation plans (filenames prefixed with `YYYY-MM-DD-` creation date)

## Build System

This project uses the **Latte** build tool, not Maven or Gradle. The build file is `project.latte`.

```bash
latte clean build          # Clean and compile
latte test                 # Run all tests (depends on build)
latte clean int            # Full integration build (clean + build + test)
latte clean int --excludePerformance --excludeTimeouts   # CI build (skip slow tests)
```

Tests use **TestNG** (not JUnit). The `java-testng` plugin supports these switches:

```bash
latte test --test=CoreTest           # Run a specific test class
latte test --onlyFailed              # Re-run only previously failed tests
latte test --onlyChanges             # Run tests affected by local changes
latte test --commitRange=HEAD~3      # Run tests affected by recent commits
latte test --skipTests               # Skip all tests (useful with int target)
```

## Key Build Details

- Java 25 required (specified in `project.latte`)
- Test JVM needs `--add-exports java.base/sun.security.x509=org.lattejava.http.tests --add-exports java.base/sun.security.util=org.lattejava.http.tests` (for self-signed cert generation in tests)
- Tests use a custom TestNG listener: `org.lattejava.http.tests.server.BaseTest$TestListener`
- Zero production dependencies; test deps: guava, protobuf-java, jackson5, restify, grpc (api, netty, protobuf, stub), netty-handler, testng, slf4j-api, slf4j-nop

## Architecture

The server processes requests on this path:

1. **HTTPServer** — top-level entry point, manages listeners and the handler
2. **HTTPServerAcceptorThread** — one per listener, accepts socket connections
3. Each connection spawns a **virtual thread** that reads/parses the request, calls the handler, and writes the response
4. **HTTPHandler** — single functional interface: `void handle(HTTPRequest req, HTTPResponse res)`

Key classes:
- `HTTPServer` / `HTTPServerConfiguration` — server lifecycle and config (builder pattern via `with*` methods)
- `HTTPListenerConfiguration` — port binding and optional TLS (certificate + private key as PEM strings)
- `HTTPRequest` / `HTTPResponse` — mutable request/response objects
- `HTTPValues` — all HTTP constants (headers, methods, status codes, content types)
- `HTTPTools` — parsing utilities (headers, query strings, URL decoding)

I/O layer (`org.lattejava.http.io`):
- `ChunkedInputStream` / `ChunkedOutputStream` — chunked transfer encoding
- `MultipartStream` / `MultipartStreamProcessor` — multipart form parsing
- `HTTPOutputStream` (in `org.lattejava.http.server.io`) — response output with optional compression and chunking

The library logs through the JDK's `System.Logger` — no SLF4J/Log4j dependency.

## Testing

Tests live in `src/test/java/org/lattejava/http/tests/`. `BaseTest` provides:
- Self-signed certificate generation via `sun.security.x509` APIs
- Server lifecycle helpers (start/stop on port 4242)
- Uses the JDK HTTP Client (`java.net.http.HttpClient`) for making test requests

`BaseSocketTest` and `BaseHTTP2RawTest` send raw bytes over a socket, for cases the JDK client won't produce (malformed preambles, smuggling attempts, raw HTTP/2 frames).

HTTPS tests require a `/etc/hosts` entry: `127.0.0.1 local.lattejava.org`

How to write a test and when a feature counts as fully tested are in `.claude/rules/java-testing.md`. Topic-specific rules in `.claude/rules/` are auto-loaded.

## When the spec doesn't settle it

Some behavior isn't decided by the RFCs: the spec is silent, says MAY, or leaves the choice to the implementation. When that happens and the best answer is in question, look at what other HTTP servers do before picking one. Compare Jetty, Netty, Tomcat, Undertow, Go `net/http` (and `x/net/http2`), Apache httpd, nginx and Envoy, whichever of them have the feature.

- Read the behavior from each project's source or official docs and link it. Don't answer from memory. If a server can't be verified, say so and leave it out of the count.
- If most of them agree, that is the direction to take in most cases. Go against it only for a stated reason, such as a security rule this server already applies.
- Put the comparison where the decision is made: a table in the issue or PR description, one row per server with its behavior and a link.
- Pin the behavior that was chosen with a test, as `.claude/rules/java-testing.md` requires for any behavior that was questioned.

## Java Module System

The project uses `module-info.java`. All public packages are exported — no internal packages are exposed to consumers. The `server/internal/` package exists but is not exported.

## License headers

Two license regimes coexist: files derived from [java-http](https://github.com/FusionAuth/java-http) keep the Apache-2.0 header and original `@author`; brand-new files use the MIT SPDX header from `.claude/rules/java-copyright.md`. Do not rewrite an Apache-2.0 header to MIT on an inherited file — check `git log` if you're unsure which regime applies.
