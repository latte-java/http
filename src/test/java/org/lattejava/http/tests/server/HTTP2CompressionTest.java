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
 * Verifies HTTP/2 response compression parity with HTTP/1 (gzip + deflate), driven over TLS-ALPN with the JDK client.
 *
 * @author Brian Pontarelli
 */
public class HTTP2CompressionTest extends BaseTest {
  private HttpClient h2Client() throws GeneralSecurityException, IOException {
    var sslContext = SecurityTools.clientContext(rootCertificate);
    return HttpClient.newBuilder().sslContext(sslContext).version(HttpClient.Version.HTTP_2).build();
  }

  @SuppressWarnings("resource")
  private HTTPServer startServer(HTTPHandler handler) {
    return startServer(handler, true);
  }

  private HTTPServer startServer(HTTPHandler handler, boolean compressByDefault) {
    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
    return makeServer("https", handler, listener).withCompressByDefault(compressByDefault).start();
  }

  @Test
  public void handler_encoded_body_is_not_compressed_again_h2() throws Exception {
    // Use case: With compression on, an HTTP/2 handler writes a body it has already encoded and sets its
    // Content-Encoding. The body and its Content-Encoding reach the client as the handler wrote them.
    byte[] encoded = "pretend this is brotli".getBytes(StandardCharsets.UTF_8);
    HTTPHandler handler = (_, res) -> {
      res.setHeader(HTTPValues.Headers.ContentEncoding, "br");
      res.setStatus(200);
      res.getOutputStream().write(encoded);
    };

    try (var server = startServer(handler); var client = h2Client()) {
      int port = server.getActualPort();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/"))
                     .header(HTTPValues.Headers.AcceptEncoding, "br, gzip")
                     .build(),
          HttpResponse.BodyHandlers.ofByteArray());

      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertEquals(resp.headers().allValues("content-encoding"), List.of("br"));
      assertEquals(resp.headers().allValues("vary"), List.of());
      assertEquals(resp.body(), encoded);
    }
  }

  @Test
  public void deflate_compresses_h2_response() throws Exception {
    String body = "deflate me ".repeat(500);
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    };

    try (var server = startServer(handler); var client = h2Client()) {
      int port = server.getActualPort();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/"))
                     .header(HTTPValues.Headers.AcceptEncoding, HTTPValues.ContentEncodings.Deflate)
                     .build(),
          HttpResponse.BodyHandlers.ofByteArray());

      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertEquals(resp.headers().firstValue("content-encoding").orElse(""), HTTPValues.ContentEncodings.Deflate);
      assertEquals(resp.headers().firstValue("vary").orElse(""), HTTPValues.Headers.AcceptEncoding);
      assertFalse(resp.headers().firstValue("content-length").isPresent(), "Content-Length must be removed when compressing");
      assertEquals(new String(inflate(resp.body()), StandardCharsets.UTF_8), body);
    }
  }

  @DataProvider
  public Object[][] contentEncodings() {
    return new Object[][]{
        {HTTPValues.ContentEncodings.Gzip},
        {HTTPValues.ContentEncodings.Deflate}
    };
  }

  @Test(dataProvider = "contentEncodings")
  public void truncated_compressed_h2_request_body(String contentEncoding) throws Exception {
    // Use case: An HTTP/2 request body that arrives whole but whose compressed data ends early is answered with 400,
    // and the handler sees a ContentDecodingException.
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, res) -> {
      try {
        req.getInputStream().readAllBytes();
      } catch (Throwable t) {
        thrown.set(t);
        throw t;
      }
      res.setStatus(200);
    };

    // Compress a body and cut off its end.
    byte[] body = "This body is compressed and then cut short. ".repeat(100).getBytes(StandardCharsets.UTF_8);
    byte[] compressed = contentEncoding.equals(HTTPValues.ContentEncodings.Gzip) ? gzip(body) : deflate(body);
    byte[] truncated = Arrays.copyOf(compressed, compressed.length - 12);

    try (var server = startServer(handler); var client = h2Client()) {
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + server.getActualPort() + "/"))
                     .header(HTTPValues.Headers.ContentEncoding, contentEncoding)
                     .POST(HttpRequest.BodyPublishers.ofByteArray(truncated))
                     .build(),
          HttpResponse.BodyHandlers.ofString());

      assertEquals(resp.statusCode(), 400);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertTrue(thrown.get() instanceof ContentDecodingException, String.valueOf(thrown.get()));
      assertTrue(thrown.get().getCause() instanceof EOFException, String.valueOf(thrown.get().getCause()));
    }
  }

  @Test
  public void unsupported_content_encoding_set_by_handler_h2() throws Exception {
    // Use case: An HTTP/2 handler that changes the Content-Encoding to a coding the server can't decode, after the
    // request passed validation, gets a ContentDecodingException when it reads the body instead of bytes that are
    // still encoded, and the request is answered with 400.
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, res) -> {
      req.setHeader(HTTPValues.Headers.ContentEncoding, "gzip, br");
      try {
        req.getInputStream().readAllBytes();
      } catch (Throwable t) {
        thrown.set(t);
        throw t;
      }
      res.setStatus(200);
    };

    try (var server = startServer(handler); var client = h2Client()) {
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + server.getActualPort() + "/"))
                     .header(HTTPValues.Headers.ContentEncoding, HTTPValues.ContentEncodings.Gzip)
                     .POST(HttpRequest.BodyPublishers.ofByteArray(gzip("Hello World".getBytes(StandardCharsets.UTF_8))))
                     .build(),
          HttpResponse.BodyHandlers.ofString());

      assertEquals(resp.statusCode(), 400);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertTrue(thrown.get() instanceof ContentDecodingException, String.valueOf(thrown.get()));
      assertEquals(thrown.get().getMessage(), "Unable to decode the request body. The server can't decode the Content-Encoding [br].");
    }
  }

  @Test
  public void gzip_compresses_h2_response() throws Exception {
    String body = "Hello world! ".repeat(500);
    HTTPHandler handler = (_, res) -> {
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);
      res.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    };

    try (var server = startServer(handler); var client = h2Client()) {
      int port = server.getActualPort();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/"))
                     .header(HTTPValues.Headers.AcceptEncoding, HTTPValues.ContentEncodings.Gzip)
                     .build(),
          HttpResponse.BodyHandlers.ofByteArray());

      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertEquals(resp.headers().firstValue("content-encoding").orElse(""), HTTPValues.ContentEncodings.Gzip);
      assertEquals(resp.headers().firstValue("vary").orElse(""), HTTPValues.Headers.AcceptEncoding);
      assertFalse(resp.headers().firstValue("content-length").isPresent(), "Content-Length must be removed when compressing");
      assertEquals(new String(ungzip(resp.body()), StandardCharsets.UTF_8), body);
    }
  }

  @Test
  public void gzip_compresses_streamed_h2_response() throws Exception {
    // Multiple write+flush calls across more than one DATA frame, all gzip-compressed end to end.
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);

      OutputStream out = res.getOutputStream();
      for (int i = 0; i < 200; i++) {
        out.write(("chunk-" + i + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
      }
      out.close();
    };

    var expected = new StringBuilder();
    for (int i = 0; i < 200; i++) {
      expected.append("chunk-").append(i).append("\n");
    }

    try (var server = startServer(handler); var client = h2Client()) {
      int port = server.getActualPort();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/"))
                     .header(HTTPValues.Headers.AcceptEncoding, HTTPValues.ContentEncodings.Gzip)
                     .build(),
          HttpResponse.BodyHandlers.ofByteArray());

      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertEquals(resp.headers().firstValue("content-encoding").orElse(""), HTTPValues.ContentEncodings.Gzip);
      assertEquals(resp.headers().firstValue("vary").orElse(""), HTTPValues.Headers.AcceptEncoding);
      assertFalse(resp.headers().firstValue("content-length").isPresent(), "Content-Length must be removed when compressing");
      assertEquals(new String(ungzip(resp.body()), StandardCharsets.UTF_8), expected.toString());
    }
  }

  @Test
  public void gzip_request_body_read_after_close_h2() throws Exception {
    // Use case: A handler that closes a compressed HTTP/2 request body without reading it and then reads from it gets
    // the end of the body, and the response is still sent.
    AtomicInteger read = new AtomicInteger(Integer.MIN_VALUE);
    HTTPHandler handler = (req, res) -> {
      InputStream is = req.getInputStream();
      is.close();
      read.set(is.read(new byte[16]));
      res.setStatus(200);
    };

    try (var server = startServer(handler); var client = h2Client()) {
      int port = server.getActualPort();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/"))
                     .header(HTTPValues.Headers.ContentEncoding, HTTPValues.ContentEncodings.Gzip)
                     .POST(HttpRequest.BodyPublishers.ofByteArray(gzip("gzip me ".repeat(500).getBytes(StandardCharsets.UTF_8))))
                     .build(),
          HttpResponse.BodyHandlers.ofString());

      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertEquals(read.get(), -1);
    }
  }

  @Test
  public void identityNotAcceptable_compresses_h2_response() throws Exception {
    // Use case: over HTTP/2, a client that rules out a body with no content coding gets a compressed response even though
    // compression is off by default.
    String body = "forced ".repeat(500);
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    };

    try (var server = startServer(handler, false); var client = h2Client()) {
      int port = server.getActualPort();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/"))
                     .header(HTTPValues.Headers.AcceptEncoding, "gzip, identity;q=0")
                     .build(),
          HttpResponse.BodyHandlers.ofByteArray());

      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertEquals(resp.headers().firstValue("content-encoding").orElse(""), HTTPValues.ContentEncodings.Gzip);
      assertEquals(resp.headers().firstValue("vary").orElse(""), HTTPValues.Headers.AcceptEncoding);
      assertFalse(resp.headers().firstValue("content-length").isPresent(), "Content-Length must be removed when compressing");
      assertEquals(new String(ungzip(resp.body()), StandardCharsets.UTF_8), body);
    }
  }

  @Test
  public void identityNotAcceptable_setCompressFalse_h2_response_uncompressed() throws Exception {
    // Use case: over HTTP/2, the handler turning compression off wins over a client that rules out a body with no content
    // coding, and the body is sent as written.
    String body = "uncompressed ".repeat(500);
    HTTPHandler handler = (_, res) -> {
      res.setCompress(false);
      res.setStatus(200);
      res.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    };

    try (var server = startServer(handler); var client = h2Client()) {
      int port = server.getActualPort();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/"))
                     .header(HTTPValues.Headers.AcceptEncoding, "gzip, identity;q=0")
                     .build(),
          HttpResponse.BodyHandlers.ofString());

      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertFalse(resp.headers().firstValue("content-encoding").isPresent(), "the handler turned compression off");
      assertEquals(resp.body(), body);
    }
  }

  @Test
  public void setCompress_false_disables_h2_compression() throws Exception {
    String body = "uncompressed ".repeat(500);
    HTTPHandler handler = (_, res) -> {
      res.setCompress(false);
      res.setStatus(200);
      res.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    };

    try (var server = startServer(handler); var client = h2Client()) {
      int port = server.getActualPort();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/"))
                     .header(HTTPValues.Headers.AcceptEncoding, HTTPValues.ContentEncodings.Gzip)
                     .build(),
          HttpResponse.BodyHandlers.ofString());

      assertEquals(resp.statusCode(), 200);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertFalse(resp.headers().firstValue("content-encoding").isPresent(), "compression disabled — no Content-Encoding");
      assertEquals(resp.body(), body);
    }
  }

  @DataProvider
  public Object[][] unsupportedEncodingBodySizes() {
    return new Object[][]{
        {27},
        {100_000}
    };
  }

  @Test(dataProvider = "unsupportedEncodingBodySizes")
  public void unsupported_request_content_encoding_h2(int bodySize) throws Exception {
    // Use case: Over HTTP/2 with TLS, a request that names a content coding the server can't decode is answered with an
    // empty 415 that lists the codings the server decodes, without calling the handler, the same answer the HTTP/1.1
    // client gets in CompressionTest. The client gets that answer whether it had sent the whole body or was still
    // sending it when the stream was reset.
    AtomicInteger handlerCalls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handlerCalls.incrementAndGet();
      res.setStatus(200);
    };

    try (var server = startServer(handler); var client = h2Client()) {
      int port = server.getActualPort();
      var resp = client.send(
          HttpRequest.newBuilder(URI.create("https://local.lattejava.org:" + port + "/"))
                     .header(HTTPValues.Headers.ContentEncoding, "br")
                     .timeout(Duration.ofSeconds(10))
                     .POST(HttpRequest.BodyPublishers.ofByteArray(new byte[bodySize]))
                     .build(),
          HttpResponse.BodyHandlers.ofString());

      assertEquals(resp.statusCode(), 415);
      assertEquals(resp.version(), HttpClient.Version.HTTP_2);
      assertEquals(resp.headers().allValues(HTTPValues.Headers.AcceptEncoding), List.of("gzip, deflate"));
      assertEquals(resp.body(), "");
      assertEquals(handlerCalls.get(), 0);
    }
  }
}
