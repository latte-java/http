/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import java.time.Duration;

import static org.testng.Assert.*;

/**
 * Tests what the {@link Instrumenter} is told about HTTP/2 connections and streams. Each test drives a raw h2c socket
 * and asserts on a {@link CountingInstrumenter}.
 *
 * @author Daniel DeGroff
 */
public class HTTP2InstrumenterTest extends BaseHTTP2RawTest {
  private static final int DATA = 0x0;

  private static final int END_HEADERS = 0x4;

  private static final int END_STREAM = 0x1;

  private static final int HEADERS = 0x1;

  /** Minimal HPACK POST: {@code :method POST}, {@code :path /}, {@code :scheme http}, {@code :authority localhost}. */
  private static final byte[] MINIMAL_HPACK_POST = {
      (byte) 0x83, (byte) 0x84, (byte) 0x86, (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'
  };

  private static final String PREFACE = "PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n";

  private static final int RST_STREAM = 0x3;

  @Test
  public void accepted_request_counted_per_stream() throws Exception {
    // Use case: Each stream the server hands to the handler counts as one accepted request, and the streams of one
    // connection share a single accepted connection.
    var instrumenter = new CountingInstrumenter();
    try (var server = h2cServer(instrumenter).start(); var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      // Two requests on the same connection.
      out.write(frame(HEADERS, END_HEADERS | END_STREAM, 1, MINIMAL_HPACK_GET));
      out.flush();
      assertEquals(readUntilResponseHeaders(sock.getInputStream()), 1);

      out.write(frame(HEADERS, END_HEADERS | END_STREAM, 3, MINIMAL_HPACK_GET));
      out.flush();
      assertEquals(readUntilResponseHeaders(sock.getInputStream()), 3);

      assertEquals(instrumenter.getConnections(), 1);
      assertEquals(instrumenter.getAcceptedRequests(), 2);
      assertEquals(instrumenter.getBadRequests(), 0);
    }
  }

  @Test
  public void bytes_read_counted_once() throws Exception {
    // Use case: Every byte the client sends is counted once at the socket, so a request body is not counted again
    // when the handler reads it.
    var instrumenter = new CountingInstrumenter();
    try (var server = h2cServer(instrumenter).start(); var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      // The handshake sent the connection preface, an empty SETTINGS frame and a SETTINGS acknowledgment.
      long sent = PREFACE.length() + 9 + 9;

      // A request with a body.
      byte[] headers = frame(HEADERS, END_HEADERS, 1, MINIMAL_HPACK_POST);
      byte[] body = frame(DATA, END_STREAM, 1, new byte[2048]);
      out.write(headers);
      out.write(body);
      out.flush();
      sent += headers.length + body.length;

      // The response arrives after the handler has read the whole body.
      assertEquals(readUntilResponseHeaders(sock.getInputStream()), 1);
      assertEquals(instrumenter.getBytesRead(), sent);
    }
  }

  @Test
  public void bytes_written_count_response_body() throws Exception {
    // Use case: Bytes written counts the response body the handler wrote, the same as HTTP/1.1, and a body sent
    // without a declared length in either direction is not reported as chunked.
    var instrumenter = new CountingInstrumenter();
    byte[] responseBody = new byte[3000];
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      res.setStatus(200);
      res.getOutputStream().write(responseBody);
    };

    try (var server = h2cServer(instrumenter).withHandler(handler).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      // A request body with no content-length.
      out.write(frame(HEADERS, END_HEADERS, 1, MINIMAL_HPACK_POST));
      out.write(frame(DATA, END_STREAM, 1, new byte[64]));
      out.flush();

      // Read to the end of the response.
      awaitFrame(sock.getInputStream(), DATA, END_STREAM);

      assertEquals(instrumenter.getBytesWritten(), responseBody.length);
      assertEquals(instrumenter.getChunkedRequests(), 0);
      assertEquals(instrumenter.getChunkedResponses(), 0);
    }
  }

  @Test
  public void client_reset_not_counted_as_bad_request() throws Exception {
    // Use case: A client that cancels its own stream has not sent a bad request, and the connection stays open and
    // is not counted as closed.
    var instrumenter = new CountingInstrumenter();
    try (var server = h2cServer(instrumenter).start(); var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      // Open a stream, leave the body unfinished, then cancel it.
      out.write(frame(HEADERS, END_HEADERS, 1, MINIMAL_HPACK_POST));
      out.write(frame(RST_STREAM, 0, 1, new byte[]{0, 0, 0, 0x8}));
      out.flush();

      // The PING ACK proves the server processed the reset.
      assertPingAcked(sock);

      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getBadRequests(), 0);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test
  public void connection_error_counted_as_closed() throws Exception {
    // Use case: A connection the server ends with an error GOAWAY counts as one closed connection and not as a bad
    // request.
    var instrumenter = new CountingInstrumenter();
    try (var server = h2cServer(instrumenter).start(); var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      // A DATA frame on the connection control stream is a connection error.
      out.write(frame(DATA, 0, 0, new byte[1]));
      out.flush();
      assertEquals(readGoaway(sock.getInputStream())[1], 0x1, "Expected GOAWAY(PROTOCOL_ERROR)");

      // The worker stops once the connection is torn down.
      awaitCount(instrumenter::getWorkers, 0);
      assertEquals(instrumenter.getClosedConnections(), 1);
      assertEquals(instrumenter.getBadRequests(), 0);
    }
  }

  @Test(groups = "timeouts")
  public void evicted_connection_counted_as_closed_once() throws Exception {
    // Use case: A connection the server evicts is counted as closed once, by the eviction itself and not a second
    // time when the connection winds down.
    var instrumenter = new CountingInstrumenter();
    try (var server = h2cServer(instrumenter).withMaxConnectionAgeDuration(Duration.ofSeconds(1)).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);

      // The eviction announces itself with a graceful GOAWAY.
      assertEquals(readGoaway(sock.getInputStream())[1], 0x0, "Expected GOAWAY(NO_ERROR)");

      awaitCount(instrumenter::getClosedConnections, 1);
      awaitCount(instrumenter::getWorkers, 0);
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  @Test
  public void failed_settings_exchange_counted_as_closed() throws Exception {
    // Use case: A connection that fails the SETTINGS exchange is ended with an error GOAWAY and counts as one closed
    // connection.
    var instrumenter = new CountingInstrumenter();
    try (var server = h2cServer(instrumenter).start(); var sock = new Socket("127.0.0.1", server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      // The preface followed by a frame that is not SETTINGS.
      out.write(PREFACE.getBytes(StandardCharsets.US_ASCII));
      out.write(frame(0x6, 0, 0, new byte[8]));
      out.flush();
      assertEquals(readGoaway(sock.getInputStream())[1], 0x1, "Expected GOAWAY(PROTOCOL_ERROR)");

      awaitCount(instrumenter::getWorkers, 0);
      assertEquals(instrumenter.getClosedConnections(), 1);
      assertEquals(instrumenter.getAcceptedRequests(), 0);
    }
  }

  @Test
  public void frames_sent_together_read_together() throws Exception {
    // Use case: Requests a cleartext client sends in one write are read from the socket in fewer reads than there are
    // requests, and each of them is answered.
    var reads = new AtomicInteger();
    var instrumenter = new CountingInstrumenter() {
      @Override
      public void readFromClient(long bytes) {
        reads.incrementAndGet();
        super.readFromClient(bytes);
      }
    };
    try (var server = h2cServer(instrumenter).start(); var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      // The reads of the handshake are over once a PING is answered.
      assertPingAcked(sock);
      int readsBefore = reads.get();

      // Several requests in one write.
      int requests = 10;
      var batch = new ByteArrayOutputStream();
      for (int i = 0; i < requests; i++) {
        batch.write(frame(HEADERS, END_HEADERS | END_STREAM, 1 + 2 * i, MINIMAL_HPACK_GET));
      }
      out.write(batch.toByteArray());
      out.flush();

      for (int i = 0; i < requests; i++) {
        assertTrue(readUntilResponseHeaders(sock.getInputStream()) > 0, "A request was not answered");
      }

      assertEquals(instrumenter.getAcceptedRequests(), requests);
      assertTrue(reads.get() - readsBefore < requests, "The requests took [" + (reads.get() - readsBefore) + "] reads");
    }
  }

  @Test
  public void graceful_client_goaway_not_counted_as_closed() throws Exception {
    // Use case: A connection the client ends with a graceful GOAWAY is an expected close, so it is not counted as a
    // closed connection.
    var instrumenter = new CountingInstrumenter();
    try (var server = h2cServer(instrumenter).start(); var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      // One request, then GOAWAY(NO_ERROR).
      out.write(frame(HEADERS, END_HEADERS | END_STREAM, 1, MINIMAL_HPACK_GET));
      out.flush();
      assertEquals(readUntilResponseHeaders(sock.getInputStream()), 1);
      out.write(frame(0x7, 0, 0, new byte[]{0, 0, 0, 1, 0, 0, 0, 0}));
      out.flush();

      awaitCount(instrumenter::getWorkers, 0);
      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test
  public void http1_counts_unchanged_on_shared_listener() throws Exception {
    // Use case: An HTTP/1.1 request on a listener that also speaks HTTP/2 reports the same counts as before: one
    // connection, one request, one worker for the life of the connection and the bytes on the wire.
    var instrumenter = new CountingInstrumenter();
    byte[] responseBody = "Hello world".getBytes(StandardCharsets.UTF_8);
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      res.setContentLength(responseBody.length);
      res.getOutputStream().write(responseBody);
    };

    try (var server = h2cServer(instrumenter).withHandler(handler).start();
         var sock = new Socket("127.0.0.1", server.getActualPort())) {
      sock.setSoTimeout(5000);

      // One request that asks the server to close the connection.
      byte[] request = "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
      sock.getOutputStream().write(request);
      sock.getOutputStream().flush();

      // Read the whole response, to the end of the connection.
      String response = new String(sock.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(response.startsWith("HTTP/1.1 200 "), "Unexpected response [" + response + "]");

      awaitCount(instrumenter::getWorkers, 0);
      assertEquals(instrumenter.getConnections(), 1);
      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getBadRequests(), 0);
      assertEquals(instrumenter.getBytesRead(), request.length);
      assertEquals(instrumenter.getBytesWritten(), responseBody.length);
      assertEquals(instrumenter.getChunkedRequests(), 0);
      assertEquals(instrumenter.getChunkedResponses(), 0);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test(dataProvider = "malformedRequests")
  public void malformed_request_counted_as_bad(String name, byte[][] frames, int acceptedRequests) throws Exception {
    // Use case: A request the server rejects as malformed is reset with a protocol error and counts as one bad
    // request. The connection stays open and is not counted as closed.
    var instrumenter = new CountingInstrumenter();
    try (var server = h2cServer(instrumenter).start(); var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      for (byte[] frame : frames) {
        out.write(frame);
      }
      out.flush();

      assertEquals(readUntilRstStream(sock.getInputStream()), 0x1, "Expected RST_STREAM(PROTOCOL_ERROR) for [" + name + "]");
      assertPingAcked(sock);

      assertEquals(instrumenter.getBadRequests(), 1);
      assertEquals(instrumenter.getAcceptedRequests(), acceptedRequests);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @DataProvider
  public Object[][] malformedRequests() {
    // content-length as a literal header field, name from the static table.
    byte[] contentLengthOne = concat(MINIMAL_HPACK_POST, new byte[]{0x0F, 0x0D, 0x01, '1'});
    byte[] contentLengthFive = concat(MINIMAL_HPACK_POST, new byte[]{0x0F, 0x0D, 0x01, '5'});
    byte[] contentLengthNotANumber = concat(MINIMAL_HPACK_POST, new byte[]{0x0F, 0x0D, 0x01, 'x'});

    return new Object[][]{
        {"missing pseudo-headers", new byte[][]{
            frame(HEADERS, END_HEADERS | END_STREAM, 1, new byte[]{(byte) 0x82})}, 0},
        {"content-length is not a number", new byte[][]{
            frame(HEADERS, END_HEADERS | END_STREAM, 1, contentLengthNotANumber)}, 0},
        {"body longer than content-length", new byte[][]{
            frame(HEADERS, END_HEADERS, 1, contentLengthOne),
            frame(DATA, END_STREAM, 1, new byte[2])}, 1},
        {"body shorter than content-length", new byte[][]{
            frame(HEADERS, END_HEADERS, 1, contentLengthFive),
            frame(DATA, END_STREAM, 1, new byte[2])}, 1},
        {"trailers that do not end the stream", new byte[][]{
            frame(HEADERS, END_HEADERS, 1, MINIMAL_HPACK_POST),
            frame(HEADERS, END_HEADERS, 1, new byte[]{0x00, 0x01, 'a', 0x01, 'b'})}, 1}
    };
  }

  @Test
  public void rejected_body_counted_as_bad_request() throws Exception {
    // Use case: A request the server answers itself with a client error status, here a body over the size limit,
    // counts as an accepted request and a bad request.
    var instrumenter = new CountingInstrumenter();
    try (var server = h2cServer(instrumenter).withMaxRequestBodySize(Map.of("*", 1024L)).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      // A body larger than the limit.
      out.write(frame(HEADERS, END_HEADERS, 1, MINIMAL_HPACK_POST));
      out.write(frame(DATA, END_STREAM, 1, new byte[2048]));
      out.flush();

      // The server answers with an error response on the stream.
      assertEquals(readUntilResponseHeaders(sock.getInputStream()), 1);
      assertPingAcked(sock);

      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getBadRequests(), 1);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test
  public void worker_counted_per_connection() throws Exception {
    // Use case: A connection is one worker for as long as it is open, however many streams it carries, and a client
    // that just disconnects is not counted as a closed connection.
    var instrumenter = new CountingInstrumenter();
    try (var server = h2cServer(instrumenter).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        sock.setSoTimeout(5000);
        var out = sock.getOutputStream();

        // Two streams on one connection.
        out.write(frame(HEADERS, END_HEADERS | END_STREAM, 1, MINIMAL_HPACK_GET));
        out.write(frame(HEADERS, END_HEADERS | END_STREAM, 3, MINIMAL_HPACK_GET));
        out.flush();
        readUntilResponseHeaders(sock.getInputStream());
        readUntilResponseHeaders(sock.getInputStream());

        assertEquals(instrumenter.getWorkers(), 1);
      }

      // The client has disconnected.
      awaitCount(instrumenter::getWorkers, 0);
      assertEquals(instrumenter.getAcceptedRequests(), 2);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test
  public void worker_start_failure_closes_connection() throws Exception {
    // Use case: An instrumenter that fails when the worker starts does not leave the connection open. The server
    // closes it and still reports the worker as stopped, the same as HTTP/1.1.
    var stopped = new CountDownLatch(1);
    var instrumenter = new CountingInstrumenter() {
      @Override
      public void workerStarted() {
        throw new IllegalStateException("Instrumenter failure");
      }

      @Override
      public void workerStopped() {
        stopped.countDown();
      }
    };

    try (var server = h2cServer(instrumenter).start(); var sock = new Socket("127.0.0.1", server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      // The preface and an empty SETTINGS frame.
      out.write(PREFACE.getBytes(StandardCharsets.US_ASCII));
      out.write(frame(0x4, 0, 0, new byte[0]));
      out.flush();

      // The server closes the connection without serving it.
      assertEquals(sock.getInputStream().read(), -1);
      assertTrue(stopped.await(5, TimeUnit.SECONDS));
      assertEquals(instrumenter.getAcceptedRequests(), 0);
    }
  }

  private void awaitCount(LongSupplier counter, long expected) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 5_000;
    while (counter.getAsLong() != expected && System.currentTimeMillis() < deadline) {
      Thread.sleep(20);
    }
    assertEquals(counter.getAsLong(), expected);
  }

  private byte[] concat(byte[] first, byte[] second) {
    byte[] result = Arrays.copyOf(first, first.length + second.length);
    System.arraycopy(second, 0, result, first.length, second.length);
    return result;
  }

  private byte[] frame(int type, int flags, int streamId, byte[] payload) {
    try {
      var out = new ByteArrayOutputStream();
      writeFrameHeader(out, payload.length, type, flags, streamId);
      out.write(payload);
      return out.toByteArray();
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  /** An unstarted h2c prior-knowledge server whose handler reads the request body and responds with an empty 200. */
  private HTTPServer h2cServer(Instrumenter instrumenter) {
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      res.setStatus(200);
    };
    return makeServer("http", handler, sniffListener()).withInstrumenter(instrumenter);
  }
}
