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

      writeRequest(socket.getOutputStream(), 1, contentEncodings, contentLength ? Body.WITH_CONTENT_LENGTH : Body.WITHOUT_CONTENT_LENGTH, body);

      Response response = readResponse(socket.getInputStream(), new HPACKDecoder(new HPACKDynamicTable(4096)), 1);
      assertEquals(response.status, "200");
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

  @Test(dataProvider = "unsupportedContentEncodings")
  public void unsupported_content_encoding_is_rejected(List<String> contentEncodings, Body body) throws Exception {
    // Use case: A request that names a content coding the server can't decode, alone or next to one it can, is answered
    // with an empty 415 without calling the handler, whether or not it has a body or a content-length header. It counts
    // as a bad request and the connection serves the next stream.
    var handlerCalls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handlerCalls.incrementAndGet();
      res.setStatus(200);
    };
    var instrumenter = new ThreadSafeCountingInstrumenter();

    try (var server = makeServer("http", handler, sniffListener()).withInstrumenter(instrumenter).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();
      var decoder = new HPACKDecoder(new HPACKDynamicTable(4096));

      // Send the whole request.
      writeRequest(out, 1, contentEncodings, body, "This body is never decoded.".getBytes(StandardCharsets.UTF_8));

      // The request is rejected with an empty response and the handler is not called.
      Response rejected = readResponse(in, decoder, 1);
      assertEquals(rejected.status, "415");
      assertEquals(rejected.bodyLength, 0);
      assertEquals(handlerCalls.get(), 0);
      assertEquals(instrumenter.getBadRequests(), 1);

      // The next stream on the same connection is served.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, HEADERS, END_HEADERS | END_STREAM, 3);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      assertEquals(readResponse(in, decoder, 3).status, "200");
      assertEquals(handlerCalls.get(), 1);
      assertEquals(instrumenter.getAcceptedRequests(), 2);
      assertEquals(instrumenter.getBadRequests(), 1);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test
  public void unsupported_content_encoding_stops_the_upload() throws Exception {
    // Use case: A request that names a content coding the server can't decode is answered with 415 before its body
    // arrives, and the stream is reset without an error so the client stops sending. Body frames already on their way
    // are ignored and the connection serves the next stream.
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
      byte[] block = requestBlock(List.of("br"), -1);
      writeFrameHeader(out, block.length, HEADERS, END_HEADERS, 1);
      out.write(block);
      out.flush();

      // The request is rejected without waiting for the body, and the stream is reset with NO_ERROR.
      assertEquals(readResponse(in, decoder, 1).status, "415");
      assertEquals(readUntilRstStream(in), 0x0);
      assertEquals(handlerCalls.get(), 0);

      // A body frame the client had already sent is ignored.
      writeFrameHeader(out, 1024, DATA, END_STREAM, 1);
      out.write(new byte[1024]);

      // The next stream on the same connection is served.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, HEADERS, END_HEADERS | END_STREAM, 3);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      assertEquals(readResponse(in, decoder, 3).status, "200");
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
    return contentEncodings.stream()
                           .flatMap(row -> Arrays.stream(Body.values()).map(body -> new Object[]{row, body}))
                           .toArray(Object[][]::new);
  }

  /**
   * Reads frames until the response on {@code streamId} ends. Frames on other streams are skipped, except a HEADERS
   * frame, which fails the test because it belongs to a response nobody is waiting for.
   */
  private Response readResponse(InputStream in, HPACKDecoder decoder, int streamId) throws Exception {
    String status = null;
    int bodyLength = 0;
    while (true) {
      int[] header = readFrameHeader(in);
      byte[] payload = in.readNBytes(header[3]);
      assertEquals(payload.length, header[3], "EOF while reading a frame payload");
      assertNotEquals(header[0], 0x7, "Unexpected GOAWAY");

      if (header[0] == HEADERS) {
        assertEquals(header[2], streamId, "Response HEADERS on an unexpected stream");
        for (var field : decoder.decode(payload)) {
          if (field.name().equals(":status")) {
            status = field.value();
          }
        }
      } else if (header[0] == DATA && header[2] == streamId) {
        bodyLength += payload.length;
      } else {
        continue;
      }

      if ((header[1] & END_STREAM) != 0) {
        return new Response(status, bodyLength);
      }
    }
  }

  /**
   * Builds the header block of a POST with one content-encoding header line per value. A {@code contentLength} of -1
   * omits the content-length header.
   */
  private byte[] requestBlock(List<String> contentEncodings, int contentLength) {
    List<HPACKDynamicTable.HeaderField> fields = new ArrayList<>();
    fields.add(new HPACKDynamicTable.HeaderField(":method", "POST"));
    fields.add(new HPACKDynamicTable.HeaderField(":path", "/"));
    fields.add(new HPACKDynamicTable.HeaderField(":scheme", "http"));
    fields.add(new HPACKDynamicTable.HeaderField(":authority", "localhost"));
    for (String contentEncoding : contentEncodings) {
      fields.add(new HPACKDynamicTable.HeaderField("content-encoding", contentEncoding));
    }
    if (contentLength != -1) {
      fields.add(new HPACKDynamicTable.HeaderField("content-length", String.valueOf(contentLength)));
    }
    return new HPACKEncoder(new HPACKDynamicTable(4096)).encode(fields);
  }

  /**
   * Sends a complete POST on {@code streamId}. The stream ends on the HEADERS frame when the request has no body and
   * on a DATA frame that carries {@code content} otherwise.
   */
  private void writeRequest(OutputStream out, int streamId, List<String> contentEncodings, Body body, byte[] content) throws Exception {
    byte[] block = requestBlock(contentEncodings, body == Body.WITH_CONTENT_LENGTH ? content.length : -1);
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

  private record Response(String status, int bodyLength) {
  }
}
