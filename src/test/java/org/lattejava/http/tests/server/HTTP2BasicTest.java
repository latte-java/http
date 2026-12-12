/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module java.net.http;
import module org.lattejava.http;
import module org.testng;

import java.time.Duration;

import static org.testng.Assert.*;

/**
 * Comprehensive HTTP/2 basic round-trip integration tests via JDK {@link HttpClient} over TLS-ALPN.
 *
 * <p>Every test explicitly asserts {@code resp.version() == HttpClient.Version.HTTP_2} to guard against
 * the JDK client's silent h1.1 fallback that fires when ALPN negotiation fails.
 *
 * @author Daniel DeGroff
 */
public class HTTP2BasicTest extends BaseHTTP2RawTest {
  @Test
  public void h1_only_response_headers_stripped_on_h2() throws Exception {
    HTTPHandler handler = (req, res) -> {
      // Handler ignorantly sets h1.1-only headers — the h2 emission path must strip them.
      res.setHeader("Connection", "close");
      res.setHeader("Transfer-Encoding", "chunked");
      res.setStatus(200);
      res.getOutputStream().close();
    };

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
    try (var server = makeServer("https", handler, listener).start()) {
      int port = server.getActualPort();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      var client = HttpClient.newBuilder()
                             .sslContext(sslContext)
                             .version(HttpClient.Version.HTTP_2)
                             .build();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/")).build(),
          HttpResponse.BodyHandlers.discarding());
      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2,
          "JDK HttpClient silently downgrades to h1.1 on ALPN failure — assert h2 explicitly");
      // The JDK h2 client would reject the response with a PROTOCOL_ERROR if the server actually sent these headers.
      // The fact that the response succeeds proves they were stripped.
      assertFalse(resp.headers().firstValue("connection").isPresent(), "Connection header must be absent in h2 response");
      assertFalse(resp.headers().firstValue("transfer-encoding").isPresent(), "Transfer-Encoding header must be absent in h2 response");
    }
  }

  @Test
  public void concurrent_streams_with_dynamic_headers_no_hpack_corruption() throws Exception {
    // Regression test for Fix 1: HPACKEncoder shared across concurrent handler threads.
    // Each request emits a unique X-Request-Path header value that falls outside the static table,
    // forcing a dynamic-table write on every stream. Without synchronization, concurrent encode()
    // calls corrupt the dynamic table and the client sees HPACK_COMPRESSION_ERROR.
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      res.setHeader("X-Request-Path", req.getPath());  // Forces dynamic-table use, varies per stream.
      res.getOutputStream().write(req.getPath().getBytes());
      res.getOutputStream().close();
    };

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
    try (var server = makeServer("https", handler, listener).start()) {
      int port = server.getActualPort();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      var client = HttpClient.newBuilder()
                             .sslContext(sslContext)
                             .version(HttpClient.Version.HTTP_2)
                             .build();
      var futures = new ArrayList<java.util.concurrent.CompletableFuture<HttpResponse<String>>>();
      for (int i = 0; i < 30; i++) {
        var uri = URI.create("https://local.lattejava.org:" + port + "/path-" + i);
        futures.add(client.sendAsync(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString()));
      }
      for (int i = 0; i < 30; i++) {
        var resp = futures.get(i).get();
        assertEquals(resp.statusCode(), 200);
        assertEquals(resp.version(), HttpClient.Version.HTTP_2,
            "JDK HttpClient silently downgrades to h1.1 on ALPN failure — assert h2 explicitly");
        assertEquals(resp.body(), "/path-" + i);
        assertEquals(resp.headers().firstValue("x-request-path").orElse(""), "/path-" + i);
      }
    }
  }

  @Test
  public void concurrent_streams_from_one_connection() throws Exception {
    var counter = new AtomicInteger();
    HTTPHandler handler = (req, res) -> {
      counter.incrementAndGet();
      res.setStatus(200);
      res.getOutputStream().write(String.valueOf(counter.get()).getBytes());
      res.getOutputStream().close();
    };

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
    try (var server = makeServer("https", handler, listener).start()) {
      int port = server.getActualPort();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      var client = HttpClient.newBuilder()
                             .sslContext(sslContext)
                             .version(HttpClient.Version.HTTP_2)
                             .build();
      var futures = new ArrayList<java.util.concurrent.CompletableFuture<HttpResponse<String>>>();
      for (int i = 0; i < 20; i++) {
        var uri = URI.create("https://local.lattejava.org:" + port + "/" + i);
        futures.add(client.sendAsync(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString()));
      }
      for (var f : futures) {
        var resp = f.get();
        assertEquals(resp.statusCode(), 200);
        assertEquals(resp.version(), HttpClient.Version.HTTP_2,
            "JDK HttpClient silently downgrades to h1.1 on ALPN failure — assert h2 explicitly");
      }
      assertEquals(counter.get(), 20);
    }
  }

  @Test
  public void get_round_trip_h2() throws Exception {
    HTTPHandler handler = (req, res) -> {
      assertEquals(req.getProtocol(), "HTTP/2.0");
      res.setStatus(200);
      res.getOutputStream().write("hello".getBytes());
      res.getOutputStream().close();
    };

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
    try (var server = makeServer("https", handler, listener).start()) {
      int port = server.getActualPort();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      var client = HttpClient.newBuilder()
                             .sslContext(sslContext)
                             .version(HttpClient.Version.HTTP_2)
                             .build();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/")).build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2,
          "JDK HttpClient silently downgrades to h1.1 on ALPN failure — assert h2 explicitly");
      assertEquals(resp.body(), "hello");
    }
  }

  @Test
  public void get_percent_encoded_path_h2() throws Exception {
    // Use case: the HTTP/2 :path pseudo-header reaches the handler exactly as sent, still percent-encoded. Decoding is
    // up to the caller; see HTTPRequestTest.path_isNotPercentDecoded for why there is no helper.
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      res.getOutputStream().write(req.getPath().getBytes(StandardCharsets.UTF_8));
      res.getOutputStream().close();
    };

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
    try (var server = makeServer("https", handler, listener).start()) {
      int port = server.getActualPort();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      var client = HttpClient.newBuilder()
                             .sslContext(sslContext)
                             .version(HttpClient.Version.HTTP_2)
                             .build();
      var uri = URI.create("https://local.lattejava.org:" + port + "/caf%C3%A9/a%2Fb/hello%20world?name=value");
      var resp = client.send(HttpRequest.newBuilder(uri).build(), HttpResponse.BodyHandlers.ofString());
      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2,
          "JDK HttpClient silently downgrades to h1.1 on ALPN failure — assert h2 explicitly");
      assertEquals(resp.body(), "/caf%C3%A9/a%2Fb/hello%20world");
    }
  }

  @Test
  public void large_body_exercises_flow_control() throws Exception {
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      res.setStatus(200);
      // Body > INITIAL_WINDOW_SIZE (65535) to exercise flow-control code paths.
      byte[] big = new byte[200_000];
      Arrays.fill(big, (byte) 'a');
      res.getOutputStream().write(big);
      res.getOutputStream().close();
    };

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
    try (var server = makeServer("https", handler, listener).start()) {
      int port = server.getActualPort();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      var client = HttpClient.newBuilder()
                             .sslContext(sslContext)
                             .version(HttpClient.Version.HTTP_2)
                             .build();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/")).build(),
          HttpResponse.BodyHandlers.ofByteArray());
      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2,
          "JDK HttpClient silently downgrades to h1.1 on ALPN failure — assert h2 explicitly");
      assertEquals(resp.body().length, 200_000);
    }
  }

  @Test
  public void post_h2_body_bytes_counted_once() throws Exception {
    // Use case: The instrumenter counts each byte of an HTTP/2 request once, body included, so the bytes read equal
    // the bytes the client sent.
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      res.setStatus(200);
    };
    var instrumenter = new CountingInstrumenter();
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);

    try (var server = makeServer("http", handler, listener).withInstrumenter(instrumenter).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        sock.setSoTimeout(5000);

        // The handshake sent the connection preface and an empty SETTINGS frame.
        long sent = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".length() + 9;

        // POST / on stream 1 with the body in one DATA frame.
        byte[] postHeaders = new byte[]{
            (byte) 0x83, // :method POST
            (byte) 0x84, // :path /
            (byte) 0x86, // :scheme http
            (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'  // :authority literal, name idx 1
        };
        writeFrameHeader(out, postHeaders.length, 0x1 /* HEADERS */, 0x4 /* END_HEADERS, no END_STREAM */, 1);
        out.write(postHeaders);
        sent += 9 + postHeaders.length;

        byte[] body = new byte[2048];
        writeFrameHeader(out, body.length, 0x0 /* DATA */, 0x1 /* END_STREAM */, 1);
        out.write(body);
        out.flush();
        sent += 9 + body.length;

        // The response arrives after the handler has read the whole body.
        assertEquals(readUntilResponseHeaders(sock.getInputStream()), 1);
        assertEquals(instrumenter.getBytesRead(), sent);
      }
    }
  }

  @Test
  public void post_h2_early_response_does_not_stall_upload() throws Exception {
    // Use case: A handler answers without reading a request body larger than the stream's flow-control window. The
    // client gets the response instead of waiting for window that never comes, and the connection serves another request.
    HTTPHandler handler = (_, res) -> res.setStatus(401);
    var instrumenter = new CountingInstrumenter();

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());

    try (var server = makeServer("https", handler, listener).withInstrumenter(instrumenter).start();
         var client = HttpClient.newBuilder()
                                .sslContext(SecurityTools.clientContext(rootCertificate))
                                .version(HttpClient.Version.HTTP_2)
                                .build()) {
      var request = HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + server.getActualPort() + "/"))
                               .timeout(Duration.ofSeconds(10))
                               .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[1024 * 1024]))
                               .build();

      // The upload is cut short by the response.
      var resp = client.send(request, HttpResponse.BodyHandlers.discarding());
      assertEquals(resp.statusCode(), 401);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);

      // The connection is still usable.
      resp = client.send(request, HttpResponse.BodyHandlers.discarding());
      assertEquals(resp.statusCode(), 401);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertEquals(instrumenter.getConnections(), 1);
    }
  }

  @Test
  public void post_h2_enforces_maxRequestBodySize() throws Exception {
    HTTPHandler handler = (req, res) -> {
      byte[] body = req.getInputStream().readAllBytes();
      res.setStatus(200);
      res.getOutputStream().write(body);
      res.getOutputStream().close();
    };

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());

    try (var server = makeServer("https", handler, listener)
        .withMaxRequestBodySize(Map.of("*", 1024L))  // 1 KB cap
        .start()) {

      int port = server.getActualPort();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      var client = HttpClient.newBuilder()
                             .sslContext(sslContext)
                             .version(HttpClient.Version.HTTP_2)
                             .build();

      // 2 KB body — exceeds the 1 KB cap.
      String oversizedBody = "x".repeat(2048);
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/"))
                     .POST(HttpRequest.BodyPublishers.ofString(oversizedBody))
                     .build(),
          HttpResponse.BodyHandlers.discarding());

      assertEquals(resp.statusCode(), 413,
          "HTTP/2 must enforce maxRequestBodySize — expected 413 for 2KB body against 1KB cap");
      // The 413 is sent as a proper HTTP/2 HEADERS frame, so the response must be delivered over h2.
      assertEquals(resp.version(), HttpClient.Version.HTTP_2,
          "JDK HttpClient silently downgrades to h1.1 on ALPN failure — assert h2 explicitly");
    }
  }

  /**
   * RFC 9113 §8.1 — after sending a complete response, the server MAY send {@code RST_STREAM(NO_ERROR)} to ask the
   * client to abort transmission of the rest of the request body. Without this, a client that is still uploading
   * after a 413 keeps wasting bandwidth (and locally allocated buffer/window) until it eventually notices the
   * response. Uses an h2c prior-knowledge socket so the raw frame sequence is inspectable.
   */
  @Test
  public void post_h2_rst_stream_no_error_after_413() throws Exception {
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      res.setStatus(200);
    };
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);

    try (var server = makeServer("http", handler, listener)
        .withMaxRequestBodySize(Map.of("*", 1024L))  // 1 KB cap
        .start()) {

      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        sock.setSoTimeout(5000);

        // POST / on stream 1 — HEADERS without END_STREAM, body follows. No content-length, so the cap is
        // tripped by HTTPInputStream's streaming byte counter (not the early Content-Length reject branch).
        byte[] postHeaders = new byte[]{
            (byte) 0x83, // :method POST
            (byte) 0x84, // :path /
            (byte) 0x86, // :scheme http
            (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'  // :authority literal, name idx 1
        };
        writeFrameHeader(out, postHeaders.length, 0x1 /* HEADERS */, 0x4 /* END_HEADERS, no END_STREAM */, 1);
        out.write(postHeaders);

        // DATA(2048) — exceeds the 1 KB cap; server should reject mid-read.
        byte[] body = new byte[2048];
        writeFrameHeader(out, body.length, 0x0 /* DATA */, 0, 1);
        out.write(body);
        out.flush();

        // Drain frames until RST_STREAM(NO_ERROR) on stream 1. Record whether HEADERS preceded RST_STREAM —
        // the RFC §8.1 invariant is "complete response before RST_STREAM(NO_ERROR)".
        var in = sock.getInputStream();
        boolean sawHeadersOnStream1 = false;
        int rstCode = -1;
        for (int i = 0; i < 50 && rstCode == -1; i++) {
          byte[] hdr = in.readNBytes(9);
          if (hdr.length < 9) {
            break;
          }
          int len = ((hdr[0] & 0xFF) << 16) | ((hdr[1] & 0xFF) << 8) | (hdr[2] & 0xFF);
          int type = hdr[3] & 0xFF;
          int streamId = ((hdr[5] & 0x7F) << 24) | ((hdr[6] & 0xFF) << 16) | ((hdr[7] & 0xFF) << 8) | (hdr[8] & 0xFF);
          byte[] payload = in.readNBytes(len);
          if (payload.length < len) {
            break;
          }
          if (type == 0x1 && streamId == 1) {
            sawHeadersOnStream1 = true;
          }
          if (type == 0x3 && streamId == 1) {
            rstCode = ((payload[0] & 0xFF) << 24) | ((payload[1] & 0xFF) << 16) | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
          }
        }
        assertTrue(sawHeadersOnStream1, "Expected response HEADERS on stream 1 before RST_STREAM (RFC 9113 §8.1)");
        assertEquals(rstCode, 0x0, "Expected RST_STREAM(NO_ERROR=0x0) after 413; got error code [" + rstCode + "]");

        // RFC 9113 §5.4.2 — RST_STREAM is a stream error, not a connection error. The connection must stay open
        // so subsequent requests on fresh streams continue to work.
        byte[] getHeaders = new byte[]{
            (byte) 0x82, // :method GET
            (byte) 0x84, // :path /
            (byte) 0x86, // :scheme http
            (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'
        };
        writeFrameHeader(out, getHeaders.length, 0x1, 0x4 | 0x1, 3);
        out.write(getHeaders);
        out.flush();

        boolean sawStream3Response = false;
        for (int i = 0; i < 50 && !sawStream3Response; i++) {
          byte[] hdr = in.readNBytes(9);
          if (hdr.length < 9) {
            break;
          }
          int len = ((hdr[0] & 0xFF) << 16) | ((hdr[1] & 0xFF) << 8) | (hdr[2] & 0xFF);
          int type = hdr[3] & 0xFF;
          int streamId = ((hdr[5] & 0x7F) << 24) | ((hdr[6] & 0xFF) << 16) | ((hdr[7] & 0xFF) << 8) | (hdr[8] & 0xFF);
          in.readNBytes(len);
          if (type == 0x1 && streamId == 3) {
            sawStream3Response = true;
          }
        }
        assertTrue(sawStream3Response, "Connection must stay open after RST_STREAM(NO_ERROR); stream 3 should respond");
      }
    }
  }

  @Test
  public void post_with_body_h2() throws Exception {
    HTTPHandler handler = (req, res) -> {
      byte[] body = req.getInputStream().readAllBytes();
      res.setStatus(200);
      res.getOutputStream().write(body);
      res.getOutputStream().close();
    };

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
    try (var server = makeServer("https", handler, listener).start()) {
      int port = server.getActualPort();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      var client = HttpClient.newBuilder()
                             .sslContext(sslContext)
                             .version(HttpClient.Version.HTTP_2)
                             .build();
      var body = "x".repeat(100_000);
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/"))
                     .POST(HttpRequest.BodyPublishers.ofString(body))
                     .build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2,
          "JDK HttpClient silently downgrades to h1.1 on ALPN failure — assert h2 explicitly");
      assertEquals(resp.body(), body);
    }
  }

  /**
   * RFC 9113 §5.2 — one slow handler must not stall other streams on the same connection. Stream 1's handler blocks
   * indefinitely without reading its body, filling the 16-slot input pipe and causing the connection reader to enqueue.
   * The reader must time out on pipe.offer() and RST_STREAM(CANCEL) the offending stream rather than blocking — stream
   * 3 must complete despite stream 1 being stuck.
   */
  @Test(timeOut = 30_000)
  public void slow_handler_does_not_stall_other_streams() throws Exception {
    CountDownLatch slowHandlerStarted = new CountDownLatch(1);
    AtomicBoolean releaseHandler = new AtomicBoolean(false);

    HTTPHandler handler = (req, res) -> {
      if (req.getPath().equals("/slow")) {
        slowHandlerStarted.countDown();
        // Spin-wait without consuming body — pipe fills, reader's offer times out → RST_STREAM(CANCEL).
        while (!releaseHandler.get()) {
          try {
            Thread.sleep(50);
          } catch (InterruptedException e) {
            return;
          }
        }
      }
      res.setStatus(200);
    };

    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var server = makeServer("http", handler, listener);
    // Override default 10s timeout to keep this test snappy.
    server.configuration().withHTTP2(h2 -> h2.withHandlerReadTimeout(Duration.ofSeconds(2)));
    try (var ignored = server.start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();

        // Stream 1: POST /slow with 20KB body — well over 16 × 1KB. Reader will fill the pipe and then block
        // on offer for 2s, then RST_STREAM.
        byte[] slowHeaders = new byte[]{
            (byte) 0x83, // :method POST
            (byte) 0x44, 0x05, '/', 's', 'l', 'o', 'w', // :path /slow (literal w/ indexing, name idx 4)
            (byte) 0x86, // :scheme http
            (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't',
            (byte) 0x5c, 0x05, '2', '0', '4', '8', '0'  // content-length: 20480
        };
        writeFrameHeader(out, slowHeaders.length, 0x1, 0x4 /* END_HEADERS, no END_STREAM */, 1);
        out.write(slowHeaders);

        // Fire data in chunks well past the 16-slot pipe capacity.
        byte[] chunk = new byte[1024];
        for (int i = 0; i < 20; i++) {
          writeFrameHeader(out, chunk.length, 0x0, 0, 1);
          out.write(chunk);
        }
        out.flush();
        assertTrue(slowHandlerStarted.await(3, TimeUnit.SECONDS), "Slow handler must have started");

        // Stream 3: simple GET /fast with END_STREAM — must respond promptly despite stream 1 being stuck.
        byte[] fastHeaders = new byte[]{
            (byte) 0x82, // :method GET
            (byte) 0x44, 0x05, '/', 'f', 'a', 's', 't', // :path /fast
            (byte) 0x86,
            (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'
        };
        writeFrameHeader(out, fastHeaders.length, 0x1, 0x4 | 0x1, 3);
        out.write(fastHeaders);
        out.flush();

        // Read frames until we see HEADERS on stream 3.
        sock.setSoTimeout(10_000);
        var in = sock.getInputStream();
        int sawResponseOnStreamId = -1;
        for (int i = 0; i < 50 && sawResponseOnStreamId == -1; i++) {
          byte[] hdr = in.readNBytes(9);
          if (hdr.length < 9) {
            break;
          }
          int len = ((hdr[0] & 0xFF) << 16) | ((hdr[1] & 0xFF) << 8) | (hdr[2] & 0xFF);
          int type = hdr[3] & 0xFF;
          int streamId = ((hdr[5] & 0x7F) << 24) | ((hdr[6] & 0xFF) << 16) | ((hdr[7] & 0xFF) << 8) | (hdr[8] & 0xFF);
          byte[] payload = in.readNBytes(len);
          if (payload.length < len) {
            break;
          }
          if (type == 0x1 && streamId == 3) {
            sawResponseOnStreamId = streamId;
          }
        }
        assertEquals(sawResponseOnStreamId, 3, "Expected response HEADERS on stream 3 despite stream 1 stall");

        releaseHandler.set(true);
      }
    }
  }
}
