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
 * Tests HTTP/2 request bodies sent without a content-length header, where the body ends at END_STREAM. Uses raw frames
 * because the JDK HttpClient decides on its own whether to send a content-length header.
 */
public class HTTP2RequestBodyWithoutContentLengthTest extends BaseHTTP2RawTest {
  @DataProvider
  public Object[][] brokenEncodedBodies() {
    return new Object[][]{
        {HTTPValues.ContentEncodings.Deflate, false, ZipException.class},
        {HTTPValues.ContentEncodings.Deflate, true, EOFException.class},
        {HTTPValues.ContentEncodings.Gzip, false, ZipException.class},
        {HTTPValues.ContentEncodings.Gzip, true, EOFException.class}
    };
  }

  @Test(dataProvider = "brokenEncodedBodies")
  public void broken_encoded_body_is_rejected(String contentEncoding, boolean truncated, Class<? extends Throwable> cause) throws Exception {
    // Use case: An encoded body sent without a content-length header that is not valid for its encoding, or whose
    // encoded data ends early, fails the handler's read with a ContentDecodingException and is answered with 400.
    byte[] text = "This body is encoded and then broken. ".repeat(100).getBytes(StandardCharsets.UTF_8);
    byte[] body;
    if (truncated) {
      byte[] encoded = encode(contentEncoding, text);
      body = Arrays.copyOf(encoded, encoded.length - 12);
    } else {
      body = text;
    }

    var exchange = post(body, HTTP2RequestBodyWithoutContentLengthTest::readText, null, "content-encoding", contentEncoding);

    assertTrue(exchange.outcome instanceof ContentDecodingException, String.valueOf(exchange.outcome));
    assertTrue(cause.isInstance(((Throwable) exchange.outcome).getCause()), String.valueOf(((Throwable) exchange.outcome).getCause()));
    assertEquals(exchange.status, "400");
  }

  @Test
  public void empty_encoded_body_with_zero_content_length_is_empty() throws Exception {
    // Use case: A request that names a content encoding and declares a zero content-length has no body to decode, so
    // the handler reads an empty body without an error.
    var exchange = post(new byte[0], req -> req.getInputStream().readAllBytes().length, null,
        "content-encoding", HTTPValues.ContentEncodings.Gzip, "content-length", "0");

    assertEquals(exchange.outcome, 0);
    assertEquals(exchange.status, "200");
  }

  @Test(dataProvider = "contentEncoding")
  public void empty_encoded_body_without_content_length_is_empty(String contentEncoding) throws Exception {
    // Use case: A request that has no content-length header and ends with an empty DATA frame has nothing to decode,
    // whichever content encodings it names, so the handler reads an empty body without an error.
    String[] headers = contentEncoding.isEmpty() ? new String[0] : new String[]{"content-encoding", contentEncoding};
    var exchange = post(new byte[0], HTTP2RequestBodyWithoutContentLengthTest::readText, null, headers);

    assertEquals(exchange.outcome, "");
    assertEquals(exchange.status, "200");
  }

  @DataProvider
  public Object[][] encodedBodies() {
    return new Object[][]{
        {HTTPValues.ContentEncodings.Deflate, false},
        {HTTPValues.ContentEncodings.Deflate, true},
        {HTTPValues.ContentEncodings.Gzip, false},
        {HTTPValues.ContentEncodings.Gzip, true}
    };
  }

  @Test(dataProvider = "encodedBodies")
  public void encoded_body_is_decoded(String contentEncoding, boolean contentLength) throws Exception {
    // Use case: An encoded request body reaches the handler decoded, with or without a content-length header.
    String text = "Hello HTTP/2 world. ".repeat(20);
    byte[] body = encode(contentEncoding, text.getBytes(StandardCharsets.UTF_8));

    var exchange = contentLength
        ? post(body, HTTP2RequestBodyWithoutContentLengthTest::readText, null, "content-encoding", contentEncoding, "content-length", String.valueOf(body.length))
        : post(body, HTTP2RequestBodyWithoutContentLengthTest::readText, null, "content-encoding", contentEncoding);

    assertEquals(exchange.outcome, text);
    assertEquals(exchange.status, "200");
  }

  @Test
  public void encoded_body_limit_applies_after_decompression() throws Exception {
    // Use case: Without content-length, a decoded body at the limit is delivered and one byte more is rejected.
    int limit = 1024;
    var limits = Map.of("*", (long) limit);
    String[] headers = {"content-encoding", HTTPValues.ContentEncodings.Gzip};

    var accepted = post(gzip(new byte[limit]), req -> req.getInputStream().readAllBytes().length, limits, headers);
    assertEquals(accepted.outcome, limit);
    assertEquals(accepted.status, "200");

    // The encoded body fits, so only the decoded byte count can trigger the rejection.
    byte[] compressed = gzip(new byte[limit + 1]);
    assertTrue(compressed.length < limit);
    var rejected = post(compressed, req -> req.getInputStream().readAllBytes().length, limits, headers);
    assertTrue(rejected.outcome instanceof ContentTooLargeException, String.valueOf(rejected.outcome));
    assertEquals(((ContentTooLargeException) rejected.outcome).maximumRequestSize, (long) limit);
    assertEquals(rejected.status, "413");
  }

  @Test
  public void form_body_is_parsed() throws Exception {
    // Use case: A form body sent without a content-length header is parsed into form data.
    var exchange = post("name=value&other=thing".getBytes(StandardCharsets.UTF_8), req -> req.getFormData().get("name"), null,
        "content-type", "application/x-www-form-urlencoded");

    assertEquals(exchange.outcome, List.of("value"));
    assertEquals(exchange.status, "200");
  }

  @Test
  public void max_body_size_applies() throws Exception {
    // Use case: A body sent without a content-length header that exceeds the configured maximum fails the handler's
    // read with a ContentTooLargeException and is answered with 413.
    var exchange = post(new byte[100], req -> req.getInputStream().readAllBytes().length, Map.of("*", 10L));

    assertTrue(exchange.outcome instanceof ContentTooLargeException, String.valueOf(exchange.outcome));
    assertEquals(exchange.status, "413");
  }

  @Test
  public void multipart_body_is_parsed() throws Exception {
    // Use case: A multipart body sent without a content-length header is parsed into form data.
    String body = "--bound\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\nvalue\r\n--bound--\r\n";
    var exchange = post(body.getBytes(StandardCharsets.UTF_8), req -> req.getFormData().get("name"), null,
        "content-type", "multipart/form-data; boundary=bound");

    assertEquals(exchange.outcome, List.of("value"));
    assertEquals(exchange.status, "200");
  }

  @Test
  public void plain_body_is_delivered() throws Exception {
    // Use case: An unencoded request body sent without a content-length header reaches the handler intact.
    String text = "plain body";
    var exchange = post(text.getBytes(StandardCharsets.UTF_8), HTTP2RequestBodyWithoutContentLengthTest::readText, null);

    assertEquals(exchange.outcome, text);
    assertEquals(exchange.status, "200");
  }

  @Test
  public void twice_encoded_body_is_decoded_in_reverse_order() throws Exception {
    // Use case: A body sent without a content-length header that had two encodings applied is decoded by undoing the
    // last listed encoding first, so the handler reads the original content.
    String text = "Hello HTTP/2 world. ".repeat(20);
    byte[] body = gzip(deflate(text.getBytes(StandardCharsets.UTF_8)));

    var exchange = post(body, HTTP2RequestBodyWithoutContentLengthTest::readText, null,
        "content-encoding", HTTPValues.ContentEncodings.Deflate + ", " + HTTPValues.ContentEncodings.Gzip);

    assertEquals(exchange.outcome, text);
    assertEquals(exchange.status, "200");
  }

  private static Object readText(HTTPRequest request) throws IOException {
    return new String(request.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
  }

  private byte[] encode(String contentEncoding, byte[] bytes) throws Exception {
    return contentEncoding.equals(HTTPValues.ContentEncodings.Gzip) ? gzip(bytes) : deflate(bytes);
  }

  /**
   * Sends a POST with the given extra headers (name and value pairs) and body on a new connection, ending the stream
   * on the DATA frame. Returns what {@code read} returned in the handler, or the exception it threw, along with the
   * response status.
   */
  private Exchange post(byte[] body, BodyReader read, Map<String, Long> maxRequestBodySize, String... headers) throws Exception {
    var outcome = new CompletableFuture<>();
    HTTPHandler handler = (req, res) -> {
      try {
        outcome.complete(read.read(req));
      } catch (Throwable t) {
        outcome.complete(t);
        throw t;
      }
      res.setStatus(200);
    };

    var server = makeServer("http", handler, sniffListener());
    if (maxRequestBodySize != null) {
      server.withMaxRequestBodySize(maxRequestBodySize);
    }

    // Build the request header block.
    List<HPACKDynamicTable.HeaderField> fields = new ArrayList<>();
    fields.add(new HPACKDynamicTable.HeaderField(":method", "POST"));
    fields.add(new HPACKDynamicTable.HeaderField(":path", "/"));
    fields.add(new HPACKDynamicTable.HeaderField(":scheme", "http"));
    fields.add(new HPACKDynamicTable.HeaderField(":authority", "localhost"));
    for (int i = 0; i < headers.length; i += 2) {
      fields.add(new HPACKDynamicTable.HeaderField(headers[i], headers[i + 1]));
    }
    byte[] block = new HPACKEncoder(new HPACKDynamicTable(4096)).encode(fields);

    try (var started = server.start(); var socket = openH2CConnection(started.getActualPort())) {
      socket.setSoTimeout(5_000);

      // Send the headers, then the whole body in one DATA frame that ends the stream.
      var out = socket.getOutputStream();
      writeFrameHeader(out, block.length, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1);
      out.write(block);
      writeFrameHeader(out, body.length, 0x0 /* DATA */, 0x1 /* END_STREAM */, 1);
      out.write(body);
      out.flush();

      // Read the response status from the stream's HEADERS frame.
      byte[] responseBlock = awaitFrame(socket.getInputStream(), 0x1, 0x4);
      String status = null;
      for (var field : new HPACKDecoder(new HPACKDynamicTable(4096)).decode(responseBlock)) {
        if (field.name().equals(":status")) {
          status = field.value();
        }
      }

      return new Exchange(outcome.get(5, TimeUnit.SECONDS), status);
    }
  }

  @FunctionalInterface
  private interface BodyReader {
    Object read(HTTPRequest request) throws Exception;
  }

  private record Exchange(Object outcome, String status) {
  }
}
