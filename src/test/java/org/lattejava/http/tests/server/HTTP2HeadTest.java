/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.server.internal.h2.*;

import static org.testng.Assert.*;

/**
 * Tests HEAD request handling over HTTP/2 at the frame level. Uses raw frames because the JDK HttpClient discards any
 * DATA a server sends in response to HEAD, making it impossible to verify that the server sent none.
 *
 * @author Daniel DeGroff
 */
public class HTTP2HeadTest extends BaseHTTP2RawTest {
  @Test
  public void head_compressionEnabled_headersMatchGET_noData() throws Exception {
    // Use case: A HEAD for a compressed response reports the same content coding headers as a GET and sends no content.
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.setCompress(true);
      res.setContentType("text/plain");
      res.getOutputStream().write("some content to compress".getBytes(StandardCharsets.UTF_8));
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange get = exchange(server, "GET", "accept-encoding", "gzip");
      Exchange head = exchange(server, "HEAD", "accept-encoding", "gzip");

      assertEquals(head.header("content-encoding"), "gzip");
      assertEquals(head.header("vary"), "Accept-Encoding");
      assertEquals(head.headers, get.headers);
      assertTrue(get.dataLength > 0, "The GET must carry the compressed body");
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD response must end the stream");
    }
  }

  @Test
  public void head_handlerFlushesBeforeWrite_headersMatchGET_noData() throws Exception {
    // Use case: A handler that commits the response with a flush before writing answers HEAD with the same headers as
    // a GET, and none of the body reaches the wire.
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.setContentType("text/plain");
      res.flush();
      res.getOutputStream().write("Hello World".getBytes(StandardCharsets.UTF_8));
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange get = exchange(server, "GET");
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "200");
      assertEquals(head.headers, get.headers);
      assertEquals(get.dataLength, 11);
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD response must end the stream");
    }
  }

  @Test
  public void head_handlerRewritesMethodThenThrowsProcessingException_errorStatus_noData() throws Exception {
    // Use case: A handler that changes the method of a HEAD request and then fails still gets an error response with
    // the error status and no content.
    HTTPHandler handler = (req, _) -> {
      req.setMethod(HTTPMethod.GET);
      throw new UnprocessableContentException("Nope");
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "422");
      assertEquals(head.dataLength, 0, "A HEAD error response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD error response must end the stream");
    }
  }

  @Test
  public void head_handlerRewritesMethodToGET_bodyStillSuppressed() throws Exception {
    // Use case: A handler that changes the method of a HEAD request still has the body dropped, with the declared
    // length sent in the headers.
    HTTPHandler handler = (req, res) -> {
      req.setMethod(HTTPMethod.GET);
      byte[] body = "Hello World".getBytes(StandardCharsets.UTF_8);
      res.setStatus(200);
      res.setContentLength(body.length);
      res.getOutputStream().write(body);
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "200");
      assertEquals(head.header("content-length"), "11");
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD response must end the stream");
    }
  }

  @Test
  public void head_handlerSeesHEADMethod() throws Exception {
    // Use case: The handler observes the HEAD method as sent, on both getMethod() and isHeadRequest().
    var method = new AtomicReference<HTTPMethod>();
    var headRequest = new AtomicBoolean();
    HTTPHandler handler = (req, res) -> {
      method.set(req.getMethod());
      headRequest.set(req.isHeadRequest());
      res.setStatus(200);
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "200");
      assertEquals(method.get(), HTTPMethod.HEAD);
      assertTrue(headRequest.get());
    }
  }

  @Test
  public void head_handlerSetsContentLength_noWrite_preserved() throws Exception {
    // Use case: A handler that answers HEAD with a declared length and no body has that length sent as-is.
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      res.setContentType("application/octet-stream");
      if (req.isHeadRequest()) {
        res.setContentLength(104857600L);
      }
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "200");
      assertEquals(head.header("content-length"), "104857600");
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD response must end the stream");
    }
  }

  @Test
  public void head_handlerSetsTrailers_trailersSent_noData() throws Exception {
    // Use case: A HEAD response whose handler sets trailers carries no content and ends the stream with the trailing
    // HEADERS frame, since trailers are not content.
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.setContentType("text/plain");
      res.setTrailer("x-checksum", "abc123");
      res.getOutputStream().write("Hello World".getBytes(StandardCharsets.UTF_8));
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "200");
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");
      assertEquals(head.trailers, Map.of("x-checksum", List.of("abc123")));
      assertTrue(head.endStream, "The HEAD response must end the stream");
      assertEquals(head.endStreamFrameType, 0x1, "The trailing HEADERS frame must end the stream");
    }
  }

  @DataProvider
  public Object[][] failures() {
    // A processing exception that carries its own status, and an unexpected exception.
    return new Object[][]{
        {new UnprocessableContentException("Nope"), "422"},
        {new IllegalStateException("Nope"), "500"}
    };
  }

  @Test(dataProvider = "failures")
  public void head_handlerThrows_errorStatus_noData(RuntimeException failure, String status) throws Exception {
    // Use case: A HEAD whose handler fails is answered with the error status and no content, for a processing exception
    // and for an unexpected one.
    HTTPHandler handler = (_, _) -> {
      throw failure;
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), status);
      assertEquals(head.dataLength, 0, "A HEAD error response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD error response must end the stream");
    }
  }

  @Test
  public void head_handlerUsesWriter_headersMatchGET_noData() throws Exception {
    // Use case: A handler that writes its body through the Writer answers HEAD with the same headers as a GET, and
    // none of the body reaches the wire.
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.setContentType("text/plain; charset=UTF-8");
      res.getWriter().write("Hello World");
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange get = exchange(server, "GET");
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "200");
      assertEquals(head.headers, get.headers);
      assertEquals(get.dataLength, 11);
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD response must end the stream");
    }
  }

  @Test
  public void head_handlerWritesBody_contentLengthSent_noData() throws Exception {
    // Use case: A handler that writes a body with a declared length answers HEAD with the same headers as a GET, and
    // none of the body reaches the wire.
    HTTPHandler handler = (_, res) -> {
      byte[] body = "Hello World".getBytes(StandardCharsets.UTF_8);
      res.setStatus(200);
      res.setContentLength(body.length);
      res.setContentType("text/plain");
      res.getOutputStream().write(body);
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange get = exchange(server, "GET");
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "200");
      assertEquals(head.header("content-length"), "11");
      assertEquals(head.headers, get.headers);
      assertEquals(get.dataLength, 11);
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD response must end the stream");
    }
  }

  @Test
  public void head_handlerWritesBodyWithoutContentLength_noData() throws Exception {
    // Use case: A handler that streams a body of unknown length answers HEAD with the same headers as a GET, and none
    // of the body reaches the wire.
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.setContentType("text/plain");
      OutputStream out = res.getOutputStream();
      out.write("Hello".getBytes(StandardCharsets.UTF_8));
      out.flush();
      out.write(" World".getBytes(StandardCharsets.UTF_8));
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange get = exchange(server, "GET");
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "200");
      assertEquals(head.headers, get.headers);
      assertEquals(get.dataLength, 11);
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD response must end the stream");
    }
  }

  @Test
  public void head_handlerWritesMoreThanFlowControlWindow_doesNotBlock() throws Exception {
    // Use case: A handler that answers HEAD with a body larger than the initial flow-control window finishes without
    // any window credit from the client, and the stream ends with an empty DATA frame.
    var handlerCompleted = new AtomicBoolean();
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.setContentType("application/octet-stream");
      res.getOutputStream().write(new byte[256 * 1024]);
      handlerCompleted.set(true);
    };

    try (var server = makeH2CServer(handler).start()) {
      // The exchange never sends WINDOW_UPDATE, so a handler blocked on flow control would time out the read.
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "200");
      assertTrue(handlerCompleted.get(), "The handler must not block on flow control for a suppressed body");
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD response must end the stream");
      assertEquals(head.endStreamFrameType, 0x0, "An empty DATA frame must end the stream");
    }
  }

  @Test
  public void head_statusNoContent_handlerWritesBytes_noData() throws Exception {
    // Use case: A HEAD answered with a no-content status carries that status and no content, even when the handler
    // writes a body.
    HTTPHandler handler = (_, res) -> {
      res.setStatus(204);
      res.getOutputStream().write("Hello World".getBytes(StandardCharsets.UTF_8));
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "204");
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD response must end the stream");
    }
  }

  @Test
  public void head_statusNotModified_handlerWritesBytes_noData() throws Exception {
    // Use case: A HEAD answered with a not-modified status carries that status and its validator and no content, even
    // when the handler writes a body.
    HTTPHandler handler = (_, res) -> {
      res.setStatus(304);
      res.setHeader("ETag", "\"abc123\"");
      res.getOutputStream().write("Hello World".getBytes(StandardCharsets.UTF_8));
    };

    try (var server = makeH2CServer(handler).start()) {
      Exchange head = exchange(server, "HEAD");

      assertEquals(head.header(":status"), "304");
      assertEquals(head.header("etag"), "\"abc123\"");
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");
      assertTrue(head.endStream, "The HEAD response must end the stream");
    }
  }

  @Test
  public void head_thenGet_onSameConnection_bothSucceed() throws Exception {
    // Use case: Suppressing the body of a HEAD on one stream leaves a GET on a later stream of the same connection
    // with its body intact.
    HTTPHandler handler = (_, res) -> {
      byte[] body = "Hello".getBytes(StandardCharsets.UTF_8);
      res.setStatus(200);
      res.setContentLength(body.length);
      res.getOutputStream().write(body);
    };

    try (var server = makeH2CServer(handler).start(); var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var encoder = new HPACKEncoder(new HPACKDynamicTable(4096));
      var decoder = new HPACKDecoder(new HPACKDynamicTable(4096));

      // First: HEAD
      Exchange head = exchange(sock, encoder, decoder, 1, "HEAD");
      assertEquals(head.header("content-length"), "5");
      assertEquals(head.dataLength, 0, "A HEAD response must not carry content in DATA frames");

      // Second: GET on the same connection
      Exchange get = exchange(sock, encoder, decoder, 3, "GET");
      assertEquals(get.header("content-length"), "5");
      assertEquals(get.dataLength, 5);
    }
  }

  /**
   * Sends a bodyless request on a new connection and reads the whole response.
   */
  private Exchange exchange(HTTPServer server, String method, String... extraHeaders) throws Exception {
    try (var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      return exchange(sock, new HPACKEncoder(new HPACKDynamicTable(4096)), new HPACKDecoder(new HPACKDynamicTable(4096)), 1, method, extraHeaders);
    }
  }

  /**
   * Sends a bodyless request on the given stream and reads frames until that stream ends, collecting the decoded
   * response headers and trailers, the number of DATA payload bytes, and the type of the frame that ended the stream.
   */
  private Exchange exchange(Socket sock, HPACKEncoder encoder, HPACKDecoder decoder, int streamId, String method,
                            String... extraHeaders) throws Exception {
    List<HPACKDynamicTable.HeaderField> fields = new ArrayList<>();
    fields.add(new HPACKDynamicTable.HeaderField(":method", method));
    fields.add(new HPACKDynamicTable.HeaderField(":path", "/"));
    fields.add(new HPACKDynamicTable.HeaderField(":scheme", "http"));
    fields.add(new HPACKDynamicTable.HeaderField(":authority", "localhost"));
    for (int i = 0; i < extraHeaders.length; i += 2) {
      fields.add(new HPACKDynamicTable.HeaderField(extraHeaders[i], extraHeaders[i + 1]));
    }

    byte[] block = encoder.encode(fields);
    var out = sock.getOutputStream();
    writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, streamId); // HEADERS, END_HEADERS | END_STREAM
    out.write(block);
    out.flush();

    var in = sock.getInputStream();
    var result = new Exchange();
    while (!result.endStream) {
      int[] frame = readFrameHeader(in);
      byte[] payload = in.readNBytes(frame[3]);
      if (frame[2] != streamId) {
        continue;
      }

      if (frame[0] == 0x1) { // HEADERS
        assertEquals(frame[1] & 0x4, 0x4, "Expected the response header block to fit a single HEADERS frame");
        // The first HEADERS frame is the response header block; a later one carries trailers.
        var target = result.headers.isEmpty() ? result.headers : result.trailers;
        for (var field : decoder.decode(payload)) {
          target.computeIfAbsent(field.name(), _ -> new ArrayList<>()).add(field.value());
        }
      } else if (frame[0] == 0x0) { // DATA
        result.dataLength += payload.length;
      } else if (frame[0] == 0x3) { // RST_STREAM
        break;
      }

      result.endStream = (frame[1] & 0x1) != 0;
      if (result.endStream) {
        result.endStreamFrameType = frame[0];
      }
    }

    return result;
  }

  private HTTPServer makeH2CServer(HTTPHandler handler) {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    // Suppress auto-Date so the HEAD and GET header comparisons stay deterministic.
    return makeServer("http", handler, listener).withSendDateHeader(false);
  }

  private static class Exchange {
    public final Map<String, List<String>> headers = new LinkedHashMap<>();

    public final Map<String, List<String>> trailers = new LinkedHashMap<>();

    public int dataLength;

    public boolean endStream;

    public int endStreamFrameType = -1;

    public String header(String name) {
      List<String> values = headers.get(name);
      return values != null ? values.getFirst() : null;
    }
  }
}
