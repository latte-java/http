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
 * Tests which request content codings an HTTP/2 stream accepts. The codings the server can decode are decoded, and a
 * request that names any other coding is answered with 415 before the handler runs, as it is on HTTP/1.1 (see the
 * rejected requests in {@link HTTP11SocketTest}). Uses raw frames to control the content-length header, the letter
 * case and the number of content-encoding header lines.
 */
public class HTTP2RequestContentEncodingTest extends BaseHTTP2RawTest {
  private static final int DATA = 0x0;
  private static final int END_HEADERS = 0x4;
  private static final int END_STREAM = 0x1;
  private static final int HEADERS = 0x1;
  private static final int RST_STREAM = 0x3;

  @Test
  public void malformed_content_length_is_reset_before_unsupported_content_encoding() throws Exception {
    // Use case: A request that is malformed because of its content-length is reset with a protocol error even when it
    // also names a content coding the server can't decode. It gets no response and the handler is not called.
    var handlerCalls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handlerCalls.incrementAndGet();
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      byte[] block = requestBlock("POST", "content-encoding", "br", "content-length", "one");
      writeFrameHeader(out, block.length, HEADERS, END_HEADERS | END_STREAM, 1);
      out.write(block);
      out.flush();

      // The first frame on the stream is the reset.
      while (true) {
        int[] header = readFrameHeader(in);
        byte[] payload = in.readNBytes(header[3]);
        assertNotEquals(header[0], 0x7, "Unexpected GOAWAY");
        if (header[2] == 1) {
          assertEquals(header[0], RST_STREAM);
          assertEquals(ByteBuffer.wrap(payload).getInt(), 0x1 /* PROTOCOL_ERROR */);
          break;
        }
      }

      assertPingAcked(socket);
      assertEquals(handlerCalls.get(), 0);
    }
  }

  @Test
  public void rejected_request_releases_its_stream_slot() throws Exception {
    // Use case: A request rejected for its content coding does not hold a concurrent stream slot once it is answered,
    // so with room for a single stream the next request is served and not refused.
    HTTPHandler handler = (_, res) -> res.setStatus(200);

    try (var server = makeServer("http", handler, sniffListener()).withHTTP2(h2 -> h2.withMaxConcurrentStreams(1)).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();
      var decoder = new HPACKDecoder(new HPACKDynamicTable(4096));

      // The request ends with its headers, so the stream closes when the answer is sent. No reset follows.
      writeRequest(out, 1, "POST", List.of("br"), Body.NONE, new byte[0]);
      assertEquals(readResponse(in, decoder, 1).status(), "415");

      // The single slot is free again.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, HEADERS, END_HEADERS | END_STREAM, 3);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      assertEquals(readResponse(in, decoder, 3).status(), "200");
    }
  }

  @Test(dataProvider = "supportedContentEncodings")
  public void supported_content_encoding_is_decoded(List<String> contentEncodings, boolean contentLength) throws Exception {
    // Use case: A request body encoded with the codings the server supports reaches the handler decoded, whatever the
    // letter case of the coding names and whether they arrive as one list or on separate header lines.
    String text = "These pretzels are making me thirsty. ".repeat(20);
    var received = new AtomicReference<String>();
    HTTPHandler handler = (req, res) -> {
      received.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);

      // Apply the codings to the body in the order they are listed.
      byte[] body = text.getBytes(StandardCharsets.UTF_8);
      for (String contentEncoding : String.join(",", contentEncodings).split(",")) {
        body = contentEncoding.trim().equalsIgnoreCase(HTTPValues.ContentEncodings.Deflate) ? deflate(body) : gzip(body);
      }

      writeRequest(socket.getOutputStream(), 1, "POST", contentEncodings, contentLength ? Body.WITH_CONTENT_LENGTH : Body.WITHOUT_CONTENT_LENGTH, body);

      Response response = readResponse(socket.getInputStream(), new HPACKDecoder(new HPACKDynamicTable(4096)), 1);
      assertEquals(response.status(), "200");
      assertEquals(received.get(), text);
    }
  }

  @DataProvider
  public Object[][] supportedContentEncodings() {
    List<List<String>> contentEncodings = List.of(
        List.of("gzip"),
        List.of("deflate"),
        List.of("gzip, deflate"),
        List.of("deflate, gzip"),
        List.of("deflate", "gzip"),
        List.of("GZip"),
        List.of("DEFLATE"),
        List.of("x-gzip")
    );
    return contentEncodings.stream()
                           .flatMap(row -> Stream.of(new Object[]{row, true}, new Object[]{row, false}))
                           .toArray(Object[][]::new);
  }

  @Test
  public void undecodable_charset_is_rejected_before_unsupported_content_encoding() throws Exception {
    // Use case: A request with a Content-Type charset that can't be decoded and a content coding the server can't
    // decode is answered with 400, the same status HTTP/1.1 picks, and the handler is not called.
    var handlerCalls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handlerCalls.incrementAndGet();
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();

      byte[] block = requestBlock("POST", "content-type", "text/plain; charset=bogus", "content-encoding", "br");
      writeFrameHeader(out, block.length, HEADERS, END_HEADERS | END_STREAM, 1);
      out.write(block);
      out.flush();

      Response response = readResponse(socket.getInputStream(), new HPACKDecoder(new HPACKDynamicTable(4096)), 1);
      assertEquals(response.status(), "400");
      assertEquals(handlerCalls.get(), 0);
    }
  }

  @Test(dataProvider = "unsupportedContentEncodings")
  public void unsupported_content_encoding_is_rejected(String method, List<String> contentEncodings, Body body) throws Exception {
    // Use case: A request that names a content coding the server can't decode, alone or next to one it can, is answered
    // with 415 without calling the handler or the unexpected exception handler, whatever its method and whether or not
    // it has a body or a content-length header. The response has no content and no header that lists the supported
    // codings. It counts as a bad request and the connection serves the next stream.
    var handlerCalls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handlerCalls.incrementAndGet();
      res.setStatus(200);
    };
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var unexpectedExceptions = new AtomicInteger();

    try (var server = makeServer("http", handler, sniffListener()).withInstrumenter(instrumenter)
                                                                 .withUnexpectedExceptionHandler(_ -> unexpectedExceptions.incrementAndGet())
                                                                 .start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();
      var decoder = new HPACKDecoder(new HPACKDynamicTable(4096));

      // Send the whole request.
      writeRequest(out, 1, method, contentEncodings, body, "This body is never decoded.".getBytes(StandardCharsets.UTF_8));

      // The request is rejected with a response that carries the status alone, and the handler is not called.
      Response rejected = readResponse(in, decoder, 1);
      assertEquals(rejected.headers(), List.of(new HPACKDynamicTable.HeaderField(":status", "415")));
      assertEquals(rejected.bodyLength(), 0);
      assertEquals(handlerCalls.get(), 0);
      assertEquals(instrumenter.getBadRequests(), 1);

      // The next stream on the same connection is served.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, HEADERS, END_HEADERS | END_STREAM, 3);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      assertEquals(readResponse(in, decoder, 3).status(), "200");
      assertEquals(handlerCalls.get(), 1);
      assertEquals(instrumenter.getAcceptedRequests(), 2);
      assertEquals(instrumenter.getBadRequests(), 1);
      assertEquals(instrumenter.getClosedConnections(), 0);
      assertEquals(unexpectedExceptions.get(), 0);
    }
  }

  @Test
  public void unsupported_content_encoding_stops_the_upload() throws Exception {
    // Use case: A request that names a content coding the server can't decode is answered with 415 before its body
    // arrives, and the stream is reset without an error so the client stops sending. Body frames and trailers already
    // on their way are ignored and the connection serves the next stream.
    var handlerCalls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handlerCalls.incrementAndGet();
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();
      var decoder = new HPACKDecoder(new HPACKDynamicTable(4096));

      // Send only the request headers. The body is still to come.
      byte[] block = requestBlock("POST", "content-encoding", "br");
      writeFrameHeader(out, block.length, HEADERS, END_HEADERS, 1);
      out.write(block);
      out.flush();

      // The request is rejected without waiting for the body, and the stream is reset with NO_ERROR.
      assertEquals(readResponse(in, decoder, 1).status(), "415");
      assertEquals(readUntilRstStream(in), 0x0);
      assertEquals(handlerCalls.get(), 0);

      // A body frame and the trailers the client had already sent are ignored.
      writeFrameHeader(out, 1024, DATA, 0, 1);
      out.write(new byte[1024]);
      byte[] trailers = {0x00, 0x01, 'a', 0x01, 'b'};
      writeFrameHeader(out, trailers.length, HEADERS, END_HEADERS | END_STREAM, 1);
      out.write(trailers);

      // The next stream on the same connection is served.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, HEADERS, END_HEADERS | END_STREAM, 3);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      assertEquals(readResponse(in, decoder, 3).status(), "200");
      assertEquals(handlerCalls.get(), 1);
    }
  }

  @DataProvider
  public Object[][] unsupportedContentEncodings() {
    List<List<String>> contentEncodings = List.of(
        List.of("br"),
        List.of("identity"),
        List.of("gzip, br"),
        List.of("br, gzip"),
        List.of("gzip", "br")
    );
    // Every coding list on a POST with each kind of body, then the methods that never have one.
    return Stream.concat(
        contentEncodings.stream().flatMap(row -> Arrays.stream(Body.values()).map(body -> new Object[]{"POST", row, body})),
        Stream.of(new Object[]{"GET", List.of("br"), Body.NONE}, new Object[]{"HEAD", List.of("br"), Body.NONE})
    ).toArray(Object[][]::new);
  }

  /**
   * Reads frames until the response on {@code streamId} ends. Frames on other streams are skipped, except a HEADERS
   * frame, which fails the test because it belongs to a response nobody is waiting for.
   */
  private Response readResponse(InputStream in, HPACKDecoder decoder, int streamId) throws Exception {
    List<HPACKDynamicTable.HeaderField> headers = null;
    int bodyLength = 0;
    while (true) {
      int[] header = readFrameHeader(in);
      byte[] payload = in.readNBytes(header[3]);
      assertEquals(payload.length, header[3], "EOF while reading a frame payload");
      assertNotEquals(header[0], 0x7, "Unexpected GOAWAY");

      if (header[0] == HEADERS) {
        assertEquals(header[2], streamId, "Response HEADERS on an unexpected stream");
        headers = decoder.decode(payload);
      } else if (header[0] == DATA && header[2] == streamId) {
        bodyLength += payload.length;
      } else {
        continue;
      }

      if ((header[1] & END_STREAM) != 0) {
        return new Response(headers, bodyLength);
      }
    }
  }

  /**
   * Builds the header block of a request with the given method and extra headers (name and value pairs).
   */
  private byte[] requestBlock(String method, String... headers) {
    List<HPACKDynamicTable.HeaderField> fields = new ArrayList<>();
    fields.add(new HPACKDynamicTable.HeaderField(":method", method));
    fields.add(new HPACKDynamicTable.HeaderField(":path", "/"));
    fields.add(new HPACKDynamicTable.HeaderField(":scheme", "http"));
    fields.add(new HPACKDynamicTable.HeaderField(":authority", "localhost"));
    for (int i = 0; i < headers.length; i += 2) {
      fields.add(new HPACKDynamicTable.HeaderField(headers[i], headers[i + 1]));
    }
    return new HPACKEncoder(new HPACKDynamicTable(4096)).encode(fields);
  }

  /**
   * Sends a complete request on {@code streamId} with one content-encoding header line per value. The stream ends on
   * the HEADERS frame when the request has no body and on a DATA frame that carries {@code content} otherwise.
   */
  private void writeRequest(OutputStream out, int streamId, String method, List<String> contentEncodings, Body body, byte[] content) throws Exception {
    List<String> headers = new ArrayList<>();
    for (String contentEncoding : contentEncodings) {
      headers.add("content-encoding");
      headers.add(contentEncoding);
    }
    if (body == Body.WITH_CONTENT_LENGTH) {
      headers.add("content-length");
      headers.add(String.valueOf(content.length));
    }

    byte[] block = requestBlock(method, headers.toArray(String[]::new));
    writeFrameHeader(out, block.length, HEADERS, body == Body.NONE ? END_HEADERS | END_STREAM : END_HEADERS, streamId);
    out.write(block);
    if (body != Body.NONE) {
      writeFrameHeader(out, content.length, DATA, END_STREAM, streamId);
      out.write(content);
    }
    out.flush();
  }

  private enum Body {
    NONE,
    WITHOUT_CONTENT_LENGTH,
    WITH_CONTENT_LENGTH
  }

  private record Response(List<HPACKDynamicTable.HeaderField> headers, int bodyLength) {
    private String status() {
      return headers.stream().filter(field -> field.name().equals(":status")).map(HPACKDynamicTable.HeaderField::value).findFirst().orElse(null);
    }
  }
}
