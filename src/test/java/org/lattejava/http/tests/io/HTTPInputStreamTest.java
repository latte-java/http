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
  public void drain_afterFailedRead() throws Exception {
    // Use case: Draining a body after a read of it failed to decode drains the rest of the framed body and leaves the
    // next request unread, so the connection can be reused.
    byte[] body = "This is not gzip data.".getBytes(StandardCharsets.US_ASCII);
    byte[] nextRequest = "GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(body);
    out.write(nextRequest);

    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentEncoding, HTTPValues.ContentEncodings.Gzip);
    request.setHeader(HTTPValues.Headers.ContentLength, body.length + "");
    var pushback = new PushbackInputStream(new ByteArrayInputStream(out.toByteArray()), null);
    var stream = new HTTPInputStream(new HTTPServerConfiguration(), request, pushback, -1);

    expectThrows(ContentDecodingException.class, stream::read);
    stream.drain();
    assertTrue(stream.isFinished());
    assertFalse(stream.isTruncated());

    // Only the next request is left on the connection.
    assertEquals(pushback.readAllBytes(), nextRequest);
  }

  @Test
  public void drain_atMaximum() throws Exception {
    // Use case: An unread body exactly the size of the drain limit is fully drained and the byte count is returned.
    var stream = unreadBody(1024, 1024);
    assertEquals(stream.drain(), 1024);
    assertEquals(stream.drain(), 0);
  }

  @Test
  public void drain_chunked_marksBodyFinished() throws Exception {
    // Use case: Draining a chunked body the handler never read reaches the end of the body, so the stream reports
    // finished.
    //
    // Why: See drain_marksBodyFinished. The drain reads the framed body directly for chunked bodies as well.
    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.TransferEncoding, HTTPValues.TransferEncodings.Chunked);
    byte[] body = "5\r\nHello\r\n0\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
    var pushback = new PushbackInputStream(new ByteArrayInputStream(body), null);
    var stream = new HTTPInputStream(new HTTPServerConfiguration(), request, pushback, -1);

    assertFalse(stream.isFinished());
    stream.drain();
    assertTrue(stream.isFinished());
    assertFalse(stream.isTruncated());
  }

  @Test
  public void drain_marksBodyFinished() throws Exception {
    // Use case: Draining a body the handler never read reaches the end of the body, so the stream reports finished.
    //
    // Why: The drain reads the framed body directly and does not go through read(), which is where this state is
    // otherwise recorded. It can't go through read(), because read() enforces the maximum request size and an ignored
    // body over that size must still be drained. See drain_socket_overMaximumRequestSize. Without this, a body the
    // handler never read is never reported finished.
    var stream = unreadBody(1024, 1024);
    assertFalse(stream.isFinished());
    stream.drain();
    assertTrue(stream.isFinished());
    assertFalse(stream.isTruncated());
  }

  @Test
  public void drain_marksTruncatedBody() throws Exception {
    // Use case: Draining an unread fixed length body that ends early fails with an EOFException and the stream reports
    // truncated, not finished.
    //
    // Why: See drain_marksBodyFinished for why the drain records this itself. The connection uses isTruncated() to tell
    // a client that stopped sending its body from a server error. See drain_socket_truncatedByClient_closesWithoutResponse.
    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentLength, "100");
    var pushback = new PushbackInputStream(new ByteArrayInputStream(new byte[50]), null);
    var stream = new HTTPInputStream(new HTTPServerConfiguration(), request, pushback, -1);

    expectThrows(EOFException.class, stream::drain);
    assertTrue(stream.isTruncated());
    assertFalse(stream.isFinished());
  }

  @DataProvider
  public Object[][] failedReads() {
    // How the body is consumed, the failure of the read beneath it, and whether the body is marked truncated. A
    // connection that was reset or closed will never deliver the rest of the body. A read that timed out still may.
    return new Object[][]{
        {"drain", new SocketException("Connection reset"), true},
        {"drain", new SocketTimeoutException("Read timed out"), false},
        {"read", new SocketException("Connection reset"), true},
        {"read", new SocketTimeoutException("Read timed out"), false}
    };
  }

  @Test(dataProvider = "failedReads")
  public void isTruncated_tracksFailedRead(String operation, IOException failure, boolean truncated) throws Exception {
    // Use case: A read or a drain of the body that fails because the connection was reset or closed passes the failure
    // on and marks the body truncated, like a body that ends early. A read that timed out does not mark it.
    //
    // Why: The connection uses isTruncated() to tell a client that has left from a server error. A client that is
    // only slow is still there to answer. See read_fixedLength_resetByClient_wrappedFailure_isNotReported.
    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentLength, "100");
    var failing = new InputStream() {
      @Override
      public int read() throws IOException {
        throw failure;
      }
    };
    var stream = new HTTPInputStream(new HTTPServerConfiguration(), request, new PushbackInputStream(failing, null), -1);

    Assert.ThrowingRunnable consume = operation.equals("drain") ? stream::drain : stream::readAllBytes;
    assertSame(expectThrows(IOException.class, consume), failure);
    assertEquals(stream.isTruncated(), truncated);
    assertFalse(stream.isFinished());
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
  public void drain_socket_afterFailedRead() throws Exception {
    // Use case: When a handler catches a failed read of a body it can't decode and reads again, the second read fails
    // the same way, the server drains the body, and the keep-alive connection serves the next request.
    List<String> outcomes = Collections.synchronizedList(new ArrayList<>());
    HTTPHandler handler = (req, res) -> {
      if (req.getMethod() == HTTPMethod.POST) {
        for (int i = 0; i < 2; i++) {
          try {
            outcomes.add("Read [" + req.getInputStream().read() + "]");
          } catch (ContentDecodingException e) {
            outcomes.add(e.getClass().getSimpleName());
          }
        }
      }

      res.setStatus(200);
    };

    try (var ignore = makeServer("http", handler).withSendDateHeader(false).start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(5_000);

      // Send a body that claims to be gzip but isn't.
      String body = "This is not gzip data.";
      String post = """
          POST / HTTP/1.1\r
          Host: cyberdyne-systems.com\r
          Content-Type: text/plain\r
          Content-Encoding: gzip\r
          Content-Length: {length}\r
          \r
          """.replace("{length}", body.length() + "") + body;
      socket.getOutputStream().write(post.getBytes(StandardCharsets.US_ASCII));
      assertHTTPResponseEquals(socket, KeepAliveOK);

      // Both reads failed.
      assertEquals(new ArrayList<>(outcomes), List.of("ContentDecodingException", "ContentDecodingException"));

      // The same connection still handles a request.
      byte[] get = "GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n".getBytes(StandardCharsets.UTF_8);
      socket.getOutputStream().write(get);
      assertHTTPResponseEquals(socket, KeepAliveOK);
    }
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
  public void drain_socket_truncatedByClient_closesWithoutResponse() throws Exception {
    // Use case: When a handler closes the request body without reading it and the client stopped sending the body part
    // way through, the server closes the connection without writing a response.
    //
    // Why: Closing the body drains it, and the drain fails because the body ended early. The connection only treats
    // that failure as a client disconnect when the stream reports truncated. If the drain stops recording it, this
    // becomes a 500. This is the drain counterpart of read_fixedLength_truncatedByClient_closesWithoutResponse.
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().close();
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler).start(); var socket = new Socket("127.0.0.1", server.getActualPort())) {
      // Send half of the declared body, then close the write side.
      socket.setSoTimeout(5_000);
      socket.getOutputStream().write(("POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 100\r\n\r\n" + "x".repeat(50)).getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      socket.shutdownOutput();

      assertEquals(socket.getInputStream().readAllBytes().length, 0);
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

  @Test(dataProvider = "failedReads")
  public void read_afterFailedRead(String contentEncoding, byte[] body, long maximumContentLength,
                                   Class<? extends Exception> expected) throws Exception {
    // Use case: A read after a failed read fails the same way, instead of returning body bytes that were never decoded
    // or checked against the maximum request size.
    //
    // Why: A handler may catch the failure and read again. When the failure came while the stream was being set up, the
    // stream was left part way built, and a later read went straight to the raw body. The second read is a single byte
    // so the size check on bytes read can't trip on its own.
    HTTPRequest request = new HTTPRequest();
    if (contentEncoding != null) {
      request.setHeader(HTTPValues.Headers.ContentEncoding, contentEncoding);
    }
    request.setHeader(HTTPValues.Headers.ContentLength, body.length + "");
    var pushback = new PushbackInputStream(new ByteArrayInputStream(body), null);
    var stream = new HTTPInputStream(new HTTPServerConfiguration(), request, pushback, maximumContentLength);

    expectThrows(expected, () -> stream.read(new byte[1024]));
    expectThrows(expected, stream::read);
  }

  @DataProvider(name = "failedReads")
  public Object[][] failedReads() throws Exception {
    // A valid gzip header followed by deflate data with an invalid block type.
    byte[] corruptGzip = Arrays.copyOf(gzip("Hello".getBytes(StandardCharsets.US_ASCII)), 26);
    Arrays.fill(corruptGzip, 10, corruptGzip.length, (byte) 0xFF);

    byte[] notEncoded = "This is not encoded data.".getBytes(StandardCharsets.US_ASCII);
    return new Object[][]{
        {HTTPValues.ContentEncodings.Gzip, notEncoded, -1L, ContentDecodingException.class},    // Invalid gzip header
        {HTTPValues.ContentEncodings.Gzip, corruptGzip, -1L, ContentDecodingException.class},   // Corrupt data after a valid gzip header
        {HTTPValues.ContentEncodings.Deflate, notEncoded, -1L, ContentDecodingException.class}, // Invalid deflate data
        {null, notEncoded, 10L, ContentTooLargeException.class}                                // Content-Length over the maximum
    };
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

  @Test
  public void isFinished_tracksEndOfBody() throws Exception {
    // Use case: The stream reports finished only after a read reaches the end of the body, and a truncated body never
    // reports finished. The request body throughput check in #53 reads this from the connection reaper thread.
    var complete = unreadBody(1024, 1024);
    assertFalse(complete.isFinished());
    assertEquals(complete.readAllBytes().length, 1024);
    assertTrue(complete.isFinished());

    // A body that ends early fails the read and is truncated, not finished.
    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentLength, "100");
    var pushback = new PushbackInputStream(new ByteArrayInputStream(new byte[50]), null);
    var truncated = new HTTPInputStream(new HTTPServerConfiguration(), request, pushback, -1);
    expectThrows(EOFException.class, truncated::readAllBytes);
    assertFalse(truncated.isFinished());
    assertTrue(truncated.isTruncated());
  }

  @Test
  public void read_fixedLength_truncated() throws Exception {
    // Use case: A fixed length body that ends before Content-Length bytes arrive is reported as an EOFException, not
    // as a complete shorter body.
    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentLength, "100");
    PushbackInputStream pushbackInputStream = new PushbackInputStream(new ByteArrayInputStream(new byte[50]), null);
    HTTPInputStream httpInputStream = new HTTPInputStream(new HTTPServerConfiguration(), request, pushbackInputStream, -1);

    var e = expectThrows(EOFException.class, httpInputStream::readAllBytes);
    assertEquals(e.getMessage(), "Unexpected end of stream with [50] bytes of the fixed length body remaining.");
  }

  @Test
  public void read_fixedLength_truncatedByClient() throws Exception {
    // Use case: A client that closes its side of the connection partway through a fixed length body causes the
    // handler's read to fail with an EOFException.
    // Spec: RFC 9112 §8.
    var observed = new CompletableFuture<Object>();
    HTTPHandler handler = (req, res) -> {
      try {
        observed.complete(req.getInputStream().readAllBytes().length);
      } catch (IOException e) {
        observed.complete(e);
      }
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler).start(); var socket = new Socket("127.0.0.1", server.getActualPort())) {
      // Send half of the declared body, then close the write side.
      socket.getOutputStream().write(("POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 100\r\n\r\n" + "x".repeat(50)).getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      socket.shutdownOutput();

      assertTrue(observed.get(5, TimeUnit.SECONDS) instanceof EOFException, "Handler observed [" + observed.getNow(null) + "]");
    }
  }

  @Test
  public void read_fixedLength_truncatedByClient_closesWithoutResponse() throws Exception {
    // Use case: When the handler lets the failure from a truncated fixed length body propagate, the server closes the
    // connection without writing a response.
    // Spec: RFC 9112 §8.
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler).start(); var socket = new Socket("127.0.0.1", server.getActualPort())) {
      // Send half of the declared body, then close the write side.
      socket.setSoTimeout(5_000);
      socket.getOutputStream().write(("POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 100\r\n\r\n" + "x".repeat(50)).getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      socket.shutdownOutput();

      assertEquals(socket.getInputStream().readAllBytes().length, 0);
    }
  }

  @Test
  public void read_fixedLength_compressed_truncatedByClient_closesWithoutResponse() throws Exception {
    // Use case: A compressed fixed length body the client stops sending part way through fails the read with an
    // EOFException, not a decoding error, and the server closes the connection without writing a response.
    var thrown = new AtomicReference<Throwable>();
    var done = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      try {
        req.getInputStream().readAllBytes();
      } catch (Throwable t) {
        thrown.set(t);
        throw t;
      } finally {
        done.countDown();
      }
      res.setStatus(200);
    };

    byte[] body = "This body is compressed and only half of it is sent. ".repeat(100).getBytes(StandardCharsets.UTF_8);
    byte[] compressed = gzip(body);
    String preamble = "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Encoding: gzip\r\nContent-Length: "
        + compressed.length + "\r\n\r\n";

    try (var server = makeServer("http", handler).start(); var socket = new Socket("127.0.0.1", server.getActualPort())) {
      // Send half of the declared body, then close the write side.
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      out.write(preamble.getBytes(StandardCharsets.US_ASCII));
      out.write(compressed, 0, compressed.length / 2);
      out.flush();
      socket.shutdownOutput();

      assertEquals(socket.getInputStream().readAllBytes().length, 0);
      assertTrue(done.await(5, TimeUnit.SECONDS));
      assertTrue(thrown.get() instanceof EOFException, String.valueOf(thrown.get()));
    }
  }

  @DataProvider
  public Object[][] truncatedBodyReaders() {
    HTTPHandler bodyBytes = (req, _) -> req.getBodyBytes();
    HTTPHandler formData = (req, _) -> req.getFormData();
    return new Object[][]{
        // Content-Type, the part of the body that is sent, the handler that reads the body
        {"application/octet-stream", "x".repeat(50), bodyBytes},
        {"application/x-www-form-urlencoded", "foo=bar&baz=", formData},
        {"multipart/form-data; boundary=----boundary", """
            ------boundary\r
            Content-Disposition: form-data; name="foo"\r
            \r
            bar""", formData}
    };
  }

  @Test(dataProvider = "truncatedBodyReaders")
  public void read_fixedLength_truncatedByClient_wrappedFailure_closesWithoutResponse(String contentType, String sent,
                                                                                      HTTPHandler reader)
      throws Exception {
    // Use case: When the request methods that read the whole body fail on a truncated fixed length body, the failure
    // they wrap is still treated as a client disconnect: the server closes the connection without writing a response
    // and doesn't report an unexpected exception.
    // Spec: RFC 9112 §8.
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, res) -> {
      try {
        reader.handle(req, res);
      } catch (Throwable t) {
        thrown.set(t);
        throw t;
      }
      res.setStatus(200);
    };

    var unexpected = new AtomicReference<Throwable>();
    try (var server = makeServer("http", handler)
        .withUnexpectedExceptionHandler(context -> unexpected.set(context.getThrowable()))
        .start(); var socket = new Socket("127.0.0.1", server.getActualPort())) {
      // Send part of the declared body, then close the write side.
      socket.setSoTimeout(5_000);
      socket.getOutputStream().write(postWithUnfinishedBody(contentType, sent));
      socket.getOutputStream().flush();
      socket.shutdownOutput();

      // The connection is closed with nothing written, after the handler failed on the wrapped read.
      assertEquals(socket.getInputStream().readAllBytes().length, 0);
      assertTrue(thrown.get() instanceof BodyException, String.valueOf(thrown.get()));
      assertTrue(thrown.get().getCause() instanceof EOFException, String.valueOf(thrown.get().getCause()));
      assertNull(unexpected.get());
    }
  }

  @Test(dataProvider = "truncatedBodyReaders")
  public void read_fixedLength_resetByClient_wrappedFailure_isNotReported(String contentType, String sent,
                                                                          HTTPHandler reader)
      throws Exception {
    // Use case: When the request methods that read the whole body fail because the client reset the connection part
    // way through a fixed length body, the failure they wrap is treated as a client disconnect, like a body that ends
    // early: nothing is reported and the close isn't counted as an unexpected one.
    var handlerThread = new CompletableFuture<Thread>();
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, res) -> {
      handlerThread.complete(Thread.currentThread());
      try {
        reader.handle(req, res);
      } catch (Throwable t) {
        thrown.set(t);
        throw t;
      }
      res.setStatus(200);
    };

    var instrumenter = new ThreadSafeCountingInstrumenter();
    var unexpected = new AtomicReference<Throwable>();
    try (var ignore = makeServer("http", handler, instrumenter)
        .withUnexpectedExceptionHandler(context -> unexpected.set(context.getThrowable()))
        .start()) {
      // Send part of the declared body, and reset the connection once the handler is running.
      leaveWhileHandling("http", postWithUnfinishedBody(contentType, sent), handlerThread, new CountDownLatch(1));

      // The handler failed on the wrapped read, and the server finished with the connection without reporting it.
      assertTrue(thrown.get() instanceof BodyException, String.valueOf(thrown.get()));
      assertTrue(thrown.get().getCause() instanceof SocketException, String.valueOf(thrown.get().getCause()));
      assertNull(unexpected.get());
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test
  public void handlerFailure_afterTruncatedBody_returns500() throws Exception {
    // Use case: A handler that fails for its own reasons after it saw the truncated body is still a server error. The
    // unexpected exception handler receives the failure and a 500 is written.
    var failure = new IllegalStateException("The handler's own failure.");
    HTTPHandler handler = (req, _) -> {
      try {
        req.getBodyBytes();
      } catch (BodyException ignore) {
      }

      throw failure;
    };

    var unexpected = new AtomicReference<Throwable>();
    try (var server = makeServer("http", handler)
        .withUnexpectedExceptionHandler(context -> unexpected.set(context.getThrowable()))
        .start(); var socket = new Socket("127.0.0.1", server.getActualPort())) {
      // Send half of the declared body, then close the write side.
      socket.setSoTimeout(5_000);
      socket.getOutputStream().write(("POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 100\r\n\r\n" + "x".repeat(50)).getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      socket.shutdownOutput();

      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertTrue(response.startsWith("HTTP/1.1 500 "), response);
      assertSame(unexpected.get(), failure);
    }
  }

  @Test
  public void handlerEOFException_withUnreadBody_returns500() throws Exception {
    // Use case: An EOFException from the handler's own I/O, thrown while the request body is still unread, is a server
    // error answered with a 500. It is not mistaken for a client that stopped sending its body.
    HTTPHandler handler = (req, res) -> {
      throw new EOFException("The handler's own stream ended early.");
    };

    try (var server = makeServer("http", handler).start(); var socket = new Socket("127.0.0.1", server.getActualPort())) {
      // Send a complete request with a body the handler never reads.
      socket.setSoTimeout(5_000);
      socket.getOutputStream().write(postWithBody(100));
      socket.getOutputStream().flush();

      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertTrue(response.startsWith("HTTP/1.1 500 "), response);
    }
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

  private byte[] postWithUnfinishedBody(String contentType, String sent) {
    // The request declares more body than it carries.
    String preamble = """
        POST / HTTP/1.1\r
        Host: localhost\r
        Content-Type: {contentType}\r
        Content-Length: {length}\r
        \r
        """.replace("{contentType}", contentType).replace("{length}", (sent.length() + 50) + "");
    return (preamble + sent).getBytes(StandardCharsets.US_ASCII);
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
