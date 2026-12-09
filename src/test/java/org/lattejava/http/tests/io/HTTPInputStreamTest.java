/*
 * Copyright (c) 2025, FusionAuth, All Rights Reserved
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific
 * language governing permissions and limitations under the License.
 */
package org.lattejava.http.tests.io;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.io.PushbackInputStream;
import org.lattejava.http.tests.server.*;

import static org.testng.Assert.*;

/**
 * @author Daniel DeGroff
 */
public class HTTPInputStreamTest extends BaseTest {
  private static final String KeepAliveOK = """
      HTTP/1.1 200 \r
      connection: keep-alive\r
      content-length: 0\r
      \r
      """;

  @Test
  public void drain_atMaximum() throws Exception {
    // Use case: An unread body exactly the size of the drain limit is fully drained and the byte count is returned.
    var stream = unreadBody(1024, 1024);
    assertEquals(stream.drain(), 1024);
    assertEquals(stream.drain(), 0);
  }

  @Test
  public void drain_overMaximum() throws Exception {
    // Use case: An unread body one byte over the drain limit stops the drain with a too many bytes to drain error.
    var stream = unreadBody(1025, 1024);
    var e = expectThrows(TooManyBytesToDrainException.class, stream::drain);
    assertEquals(e.getMaximumDrainedBytes(), 1024);
    assertEquals(e.getDrainedBytes(), 1025);
  }

  @Test
  public void drain_socket_atMaximum() throws Exception {
    // Use case: When a handler ignores a body exactly the size of the drain limit, the server drains it and the
    // keep-alive connection serves the next request.
    try (var ignore = makeDrainServer().start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);

      // Send a body the handler never reads.
      socket.getOutputStream().write(postWithBody(1024));
      assertHTTPResponseEquals(socket, KeepAliveOK);

      // The same connection still handles a request.
      byte[] get = "GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n".getBytes(StandardCharsets.UTF_8);
      socket.getOutputStream().write(get);
      assertHTTPResponseEquals(socket, KeepAliveOK);
    }
  }

  @Test
  public void drain_socket_chunked_withLargeNextRequest() throws Exception {
    // Use case: When a handler ignores a chunked body and a next request larger than the chunked buffer arrived with
    // it, the server drains the body and the keep-alive connection serves the next request.
    try (var ignore = makeDrainServer().start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(5_000);

      // Send a chunked request and the next request in one write.
      socket.getOutputStream().write(chunkedPostWithLargeNextRequest());

      // Both requests are answered.
      String expected = KeepAliveOK + KeepAliveOK;
      byte[] actual = socket.getInputStream().readNBytes(expected.getBytes(StandardCharsets.UTF_8).length);
      assertEquals(new String(actual, StandardCharsets.UTF_8), expected);
    }
  }

  @Test
  public void drain_socket_compressed_atMaximum() throws Exception {
    // Use case: When a handler ignores a compressed body that is at the drain limit on the wire but inflates past it, the
    // server drains it and the keep-alive connection serves the next request.
    try (var ignore = makeDrainServer().start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);

      // Send a compressed body the handler never reads.
      socket.getOutputStream().write(postWithCompressedBody(1024));
      assertHTTPResponseEquals(socket, KeepAliveOK);

      // The same connection still handles a request.
      byte[] get = "GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n".getBytes(StandardCharsets.UTF_8);
      socket.getOutputStream().write(get);
      assertHTTPResponseEquals(socket, KeepAliveOK);
    }
  }

  @Test
  public void drain_socket_compressed_overMaximum() throws Exception {
    // Use case: When a handler ignores a compressed body that is over the drain limit on the wire, the response is still
    // sent and then the server closes the connection.
    try (var ignore = makeDrainServer().start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);

      // Send a compressed body the handler never reads.
      socket.getOutputStream().write(postWithCompressedBody(1025));
      assertHTTPResponseEquals(socket, KeepAliveOK);

      // The server closed the connection instead of reusing it.
      assertEquals(socket.getInputStream().read(), -1);
    }
  }

  @Test(dataProvider = "hugeContentLengths")
  public void drain_socket_hugeContentLength(long contentLength) throws Exception {
    // Use case: When a handler ignores a body whose Content-Length does not fit in an int and more of it arrives than
    // the drain limit, the response is still sent and then the server closes the connection without answering again.
    try (var ignore = makeDrainServer().start(); var socket = makeClientSocket("http")) {
      // A short timeout fails the test quickly if the server never finishes the drain.
      socket.setSoTimeout(5_000);

      // Send the start of a body the handler never reads.
      socket.getOutputStream().write(postWithBody(contentLength, 1025));
      assertHTTPResponseEquals(socket, KeepAliveOK);

      // The server closed the connection instead of parsing the rest of the body as another request.
      assertEquals(socket.getInputStream().read(), -1);
    }
  }

  @Test
  public void drain_socket_overMaximum() throws Exception {
    // Use case: When a handler ignores a body larger than the drain limit, the response is still sent and then the
    // server closes the connection.
    try (var ignore = makeDrainServer().start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);

      // Send a body the handler never reads.
      socket.getOutputStream().write(postWithBody(1025));
      assertHTTPResponseEquals(socket, KeepAliveOK);

      // The server closed the connection instead of reusing it.
      assertEquals(socket.getInputStream().read(), -1);
    }
  }

  @Test
  public void drain_socket_overMaximumRequestSize() throws Exception {
    // Use case: When a handler ignores a body larger than the maximum request size but within the drain limit, the
    // server drains it and the keep-alive connection serves the next request.
    try (var ignore = makeDrainServer().withMaxRequestBodySize(Map.of("*", 512L)).start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);

      // Send a body the handler never reads.
      socket.getOutputStream().write(postWithBody(1024));
      assertHTTPResponseEquals(socket, KeepAliveOK);

      // The same connection still handles a request.
      byte[] get = "GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n".getBytes(StandardCharsets.UTF_8);
      socket.getOutputStream().write(get);
      assertHTTPResponseEquals(socket, KeepAliveOK);
    }
  }

  @DataProvider(name = "hugeContentLengths")
  public Object[][] hugeContentLengths() {
    return new Object[][]{
        {2147485697L},           // 2^31 plus one more than the drain buffer
        {4294967295L},           // 2^32 - 1
        {4294967296L},           // 2^32
        {4294967297L},           // 2^32 + 1
        {8589934592L},           // 2^33
        {9223372036854775807L}   // Long.MAX_VALUE
    };
  }

  @Test
  public void read_socket_chunked_withLargeNextRequest() throws Exception {
    // Use case: When a handler reads a chunked body and a next request larger than the chunked buffer arrived with it,
    // the handler sees only the body and the keep-alive connection serves the next request with its headers intact.
    List<String> received = Collections.synchronizedList(new ArrayList<>());
    HTTPHandler handler = (req, res) -> {
      String body = new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      received.add(body + "|" + req.getHeader("X-Padding"));
      res.setStatus(200);
    };

    try (var ignore = makeServer("http", handler).withSendDateHeader(false).start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(5_000);

      // Send a chunked request and the next request in one write.
      socket.getOutputStream().write(chunkedPostWithLargeNextRequest());

      // Both requests are answered.
      String expected = KeepAliveOK + KeepAliveOK;
      byte[] actual = socket.getInputStream().readNBytes(expected.getBytes(StandardCharsets.UTF_8).length);
      assertEquals(new String(actual, StandardCharsets.UTF_8), expected);

      // The handler saw only the body of the first request, and the whole padding header of the next.
      assertEquals(new ArrayList<>(received), List.of("hello|null", "|" + "a".repeat(6000)));
    }
  }

  @Test
  public void read_socket_fixedLength_withOffset() throws Exception {
    // Use case: When a handler reads a fixed length body into a non-zero offset and the next request arrived with it,
    // the handler sees only the body and the keep-alive connection serves the next request.
    List<String> received = Collections.synchronizedList(new ArrayList<>());
    HTTPHandler handler = (req, res) -> {
      byte[] buffer = new byte[4096];
      int read = req.getInputStream().readNBytes(buffer, 7, buffer.length - 7);
      received.add(new String(buffer, 7, read, StandardCharsets.UTF_8));
      res.setStatus(200);
    };

    try (var ignore = makeServer("http", handler).withSendDateHeader(false).start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(5_000);

      // Send a request with a body and the next request in one write.
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      out.write(postWithBody(64));
      out.write("GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n".getBytes(StandardCharsets.UTF_8));
      socket.getOutputStream().write(out.toByteArray());

      // Both requests are answered.
      String expected = KeepAliveOK + KeepAliveOK;
      byte[] actual = socket.getInputStream().readNBytes(expected.getBytes(StandardCharsets.UTF_8).length);
      assertEquals(new String(actual, StandardCharsets.UTF_8), expected);

      // The handler saw only the body of the first request and no body on the next.
      assertEquals(new ArrayList<>(received), List.of("X".repeat(64), ""));
    }
  }

  @Test
  public void read_gzip_decompressedAtMaximum() throws Exception {
    // Use case: A compressed body that inflates to exactly the maximum request size is read in full.
    var stream = compressedBody(gzip(new byte[64 * 1024]), 64 * 1024);
    assertEquals(stream.readAllBytes().length, 64 * 1024);
  }

  @Test
  public void read_gzip_decompressedOverMaximum() throws Exception {
    // Use case: A small compressed body that inflates past the maximum request size is rejected while it is read, even
    // though its Content-Length is under the limit.
    byte[] compressed = gzip(new byte[64 * 1024 + 1]);
    assertTrue(compressed.length < 64 * 1024);

    var stream = compressedBody(compressed, 64 * 1024);
    var e = expectThrows(ContentTooLargeException.class, stream::readAllBytes);
    assertEquals(e.getMessage(), "The maximum request size has been exceeded. The maximum request size is [65536] bytes.");
  }

  @Test(dataProvider = "contentEncoding")
  public void read_chunked_withPushback(String contentEncoding) throws Exception {
    // Use case: A chunked body, optionally compressed, that arrives with the start of the next request is read in full
    // and the bytes read past its end are pushed back for the next request.

    String content = "These pretzels are making me thirsty. These pretzels are making me thirsty. These pretzels are making me thirsty.";
    byte[] payload = content.getBytes(StandardCharsets.UTF_8);
    int contentLength = payload.length;

    // Optionally compress
    payload = compressUsingContentEncoding(payload, contentEncoding);

    // Chunk the content, add part of the next request
    payload = chunkEncode(payload, 38, null);

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(payload);

    // Add part of the next request
    String nextRequest = "GET / HTTP/1.1\n\r";
    byte[] nextRequestBytes = nextRequest.getBytes(StandardCharsets.UTF_8);
    out.write(nextRequestBytes);

    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentEncoding, contentEncoding);
    request.setHeader(HTTPValues.Headers.TransferEncoding, "chunked");

    byte[] bytes = out.toByteArray();
    assertReadStopsAtNextRequest(bytes, content, contentLength, nextRequestBytes, nextRequestBytes.length, request);
  }

  @Test(dataProvider = "contentEncoding")
  public void read_fixedLength_withNextRequest(String contentEncoding) throws Exception {
    // Use case: A fixed length body, optionally compressed, that arrives with the start of the next request is read in
    // full without reading past its end, so nothing is pushed back and the next request is still unread.

    // Fixed length body with the start of the next request in the buffer
    String content = "These pretzels are making me thirsty. These pretzels are making me thirsty. These pretzels are making me thirsty.";
    byte[] payload = content.getBytes(StandardCharsets.UTF_8);
    int contentLength = payload.length;

    // Optionally compress
    payload = compressUsingContentEncoding(payload, contentEncoding);

    // Content-Length must be the compressed length
    int compressedLength = payload.length;

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(payload);

    // Add part of the next request
    String nextRequest = "GET / HTTP/1.1\n\r";
    byte[] nextRequestBytes = nextRequest.getBytes(StandardCharsets.UTF_8);
    out.write(nextRequestBytes);

    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentEncoding, contentEncoding);
    request.setHeader(HTTPValues.Headers.ContentLength, compressedLength + "");

    byte[] bytes = out.toByteArray();
    assertReadStopsAtNextRequest(bytes, content, contentLength, nextRequestBytes, 0, request);
  }

  @Test
  public void read_fixedLength_withOffset_leavesTheNextRequestUnread() throws Exception {
    // Use case: A read into a non-zero offset that asks for more than a fixed length body returns only the body, pushes
    // nothing back, and leaves the bytes of the next request unread.
    String content = "These pretzels are making me thirsty.";
    String nextRequest = "GET / HTTP/1.1\r\n";
    byte[] bytes = (content + nextRequest).getBytes(StandardCharsets.UTF_8);

    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentLength, String.valueOf(content.length()));
    PushbackInputStream pushbackInputStream = new PushbackInputStream(new ByteArrayInputStream(bytes), null);
    HTTPInputStream httpInputStream = new HTTPInputStream(new HTTPServerConfiguration(), request, pushbackInputStream, -1);

    // Ask for the whole body and the next request past a non-zero offset.
    int offset = 7;
    byte[] buffer = new byte[bytes.length + offset];
    int read = httpInputStream.read(buffer, offset, bytes.length);
    assertEquals(read, content.length());
    assertEquals(new String(buffer, offset, read, StandardCharsets.UTF_8), content);
    assertEquals(httpInputStream.read(buffer), -1);

    // Nothing after the body reached the caller's buffer or was pushed back.
    assertEquals(buffer[offset + read], 0);
    assertEquals(pushbackInputStream.getAvailableBufferedBytesRemaining(), 0);

    // The next read starts at the next request.
    byte[] leftOver = new byte[100];
    int leftOverRead = pushbackInputStream.read(leftOver);
    assertEquals(new String(leftOver, 0, leftOverRead, StandardCharsets.UTF_8), nextRequest);
  }

  private byte[] chunkedPostWithLargeNextRequest() {
    // The next request is larger than the chunked buffer and the two together fit in the request buffer, so one read
    // by the preamble parser can take all of it.
    String requests = """
        POST / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: text/plain\r
        Transfer-Encoding: chunked\r
        \r
        5\r
        hello\r
        0\r
        \r
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        X-Padding: {padding}\r
        \r
        """.replace("{padding}", "a".repeat(6000));

    byte[] bytes = requests.getBytes(StandardCharsets.UTF_8);
    var configuration = new HTTPServerConfiguration();
    assertTrue(bytes.length > configuration.getHTTP1Configuration().getChunkedBufferSize());
    assertTrue(bytes.length < configuration.getRequestBufferSize());
    return bytes;
  }

  private HTTPInputStream compressedBody(byte[] compressed, long maximumContentLength) {
    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentEncoding, HTTPValues.ContentEncodings.Gzip);
    request.setHeader(HTTPValues.Headers.ContentLength, compressed.length + "");
    var pushback = new PushbackInputStream(new ByteArrayInputStream(compressed), null);
    return new HTTPInputStream(new HTTPServerConfiguration(), request, pushback, maximumContentLength);
  }

  private HTTPServer makeDrainServer() {
    // The handler never reads the request body, so the server must drain it.
    return makeServer("http", (_, res) -> res.setStatus(200))
        .withMaximumBytesToDrain(1024)
        .withSendDateHeader(false);
  }

  private byte[] postWithBody(int length) {
    return postWithBody(length, length);
  }

  private byte[] postWithBody(long contentLength, int bodyLength) {
    String request = """
        POST / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: text/plain\r
        Content-Length: {length}\r
        \r
        """.replace("{length}", contentLength + "");
    return (request + "X".repeat(bodyLength)).getBytes(StandardCharsets.UTF_8);
  }

  private byte[] postWithCompressedBody(int length) throws Exception {
    // The compressed data inflates far past the drain limit. Filler after it brings the body to the requested length.
    byte[] compressed = gzip(new byte[64 * 1024]);
    assertTrue(compressed.length < length);

    String request = """
        POST / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: text/plain\r
        Content-Encoding: gzip\r
        Content-Length: {length}\r
        \r
        """.replace("{length}", length + "");

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(request.getBytes(StandardCharsets.UTF_8));
    out.write(compressed);
    out.write("X".repeat(length - compressed.length).getBytes(StandardCharsets.UTF_8));
    return out.toByteArray();
  }

  private HTTPInputStream unreadBody(int length, int maximumBytesToDrain) {
    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentLength, length + "");
    var pushback = new PushbackInputStream(new ByteArrayInputStream(new byte[length]), null);
    var configuration = new HTTPServerConfiguration().withMaximumBytesToDrain(maximumBytesToDrain);
    return new HTTPInputStream(configuration, request, pushback, -1);
  }

  private void assertReadStopsAtNextRequest(byte[] bytes, String content, int contentLength, byte[] nextRequestBytes,
                                            int expectedPushedBackLength, HTTPRequest request) throws Exception {
    int bytesAvailable = bytes.length;
    HTTPServerConfiguration configuration = new HTTPServerConfiguration().withRequestBufferSize(bytesAvailable + 100);

    ByteArrayInputStream is = new ByteArrayInputStream(bytes);
    PushbackInputStream pushbackInputStream = new PushbackInputStream(is, null);

    HTTPInputStream httpInputStream = new HTTPInputStream(configuration, request, pushbackInputStream, -1);
    byte[] buffer = new byte[configuration.getRequestBufferSize()];
    int read = httpInputStream.read(buffer);

    // Note that the HTTPInputStream read will return the number of uncompressed bytes read. So the contentLength passed in
    // needs to represent the actual length of the request body, not the value of the Content-Length sent on the request which
    // would represent the size of the compressed entity body.
    assertEquals(read, contentLength);
    assertEquals(new String(buffer, 0, read), content);

    // We should be at the end of the request, so expect -1 even though the next request follows on the connection
    int secondRead = httpInputStream.read(buffer);
    assertEquals(secondRead, -1);

    // Chunked framing reads past the end of the body and pushes the extra bytes back. Fixed length framing never reads
    // past the end of the body, so it pushes nothing back.
    assertEquals(pushbackInputStream.getAvailableBufferedBytesRemaining(), expectedPushedBackLength);

    // Next read should start at the next request
    byte[] leftOverBuffer = new byte[100];
    int leftOverRead = pushbackInputStream.read(leftOverBuffer);
    assertEquals(leftOverRead, nextRequestBytes.length);
    assertEquals(new String(leftOverBuffer, 0, leftOverRead), new String(nextRequestBytes));
  }
}
