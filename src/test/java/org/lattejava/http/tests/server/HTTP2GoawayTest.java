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
 * Verifies that graceful server shutdown emits a {@code GOAWAY(NO_ERROR)} frame to connected HTTP/2 clients.
 *
 * @author Daniel DeGroff
 */
public class HTTP2GoawayTest extends BaseHTTP2RawTest {
  /**
   * Establishes a prior-knowledge h2c connection, then closes the server and asserts that a GOAWAY frame (type
   * {@code 0x7}) is received before the connection is torn down.
   */
  @Test
  public void goaway_on_graceful_shutdown() throws Exception {
    HTTPHandler handler = (req, res) -> res.setStatus(200);
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);

    var server = makeServer("http", handler, listener).start();
    int port = server.getActualPort();

    try (var sock = new Socket("127.0.0.1", port)) {
      var out = sock.getOutputStream();
      // Send connection preface + empty SETTINGS.
      out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes());
      out.write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});
      out.flush();

      var in = sock.getInputStream();
      sock.setSoTimeout(5000);

      // Drain server's initial SETTINGS frame (header + payload).
      byte[] firstHeader = in.readNBytes(9);
      assertEquals(firstHeader.length, 9);
      int firstLength = ((firstHeader[0] & 0xFF) << 16) | ((firstHeader[1] & 0xFF) << 8) | (firstHeader[2] & 0xFF);
      in.readNBytes(firstLength);

      // Also drain SETTINGS ACK — server sends ACK in response to our empty SETTINGS.
      // We must drain all frames until we find GOAWAY, so the loop below handles this.

      // Close the server on a background thread after a short delay.
      Thread.ofVirtual().start(() -> {
        try {
          Thread.sleep(100);
          server.close();
        } catch (Exception ignore) {
        }
      });

      // Read frames until we see GOAWAY (type 0x7) or EOF.
      boolean sawGoaway = false;
      while (true) {
        byte[] header = new byte[9];
        int totalRead = 0;
        while (totalRead < 9) {
          int b = in.read();
          if (b == -1) {
            break;
          }
          header[totalRead++] = (byte) b;
        }
        if (totalRead < 9) {
          break; // EOF before a full frame header.
        }
        int frameLength = ((header[0] & 0xFF) << 16) | ((header[1] & 0xFF) << 8) | (header[2] & 0xFF);
        int frameType = header[3] & 0xFF;
        in.readNBytes(frameLength);
        if (frameType == 0x7) {
          sawGoaway = true;
          break;
        }
      }
      assertTrue(sawGoaway, "Expected GOAWAY frame on graceful shutdown");
    }
  }

  @Test
  public void close_lets_in_flight_stream_finish() throws Exception {
    // Use case: Closing the server while a handler is mid-response announces GOAWAY(NO_ERROR) covering the stream, and
    // the handler finishes so the client receives the whole body before the connection closes.
    int size = 20_000;
    var started = new CountDownLatch(1);
    var interrupted = new AtomicBoolean(false);
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      var os = res.getOutputStream();
      os.write(new byte[size / 2]);
      os.flush();
      started.countDown();
      try {
        Thread.sleep(1_000);
      } catch (InterruptedException e) {
        interrupted.set(true);
      }
      os.write(new byte[size / 2]);
      os.close();
    };
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var server = makeServer("http", handler, listener).withShutdownDuration(Duration.ofSeconds(10)).start();
    try (var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();
      byte[] request = {(byte) 0x82, (byte) 0x84, (byte) 0x86, (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'};
      writeFrameHeader(out, request.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1);
      out.write(request);
      out.flush();

      // Close the server once the handler is mid-response.
      assertTrue(started.await(5, TimeUnit.SECONDS));
      var closed = new CompletableFuture<Long>();
      Thread.ofVirtual().start(() -> {
        long start = System.currentTimeMillis();
        server.close();
        closed.complete(System.currentTimeMillis() - start);
      });

      // Read until the connection closes, collecting the body and every GOAWAY.
      long body = 0;
      boolean endStream = false;
      var goawayCodes = new ArrayList<Integer>();
      int lastGoawayStreamId = -1;
      while (true) {
        byte[] header = in.readNBytes(9);
        if (header.length < 9) {
          break;
        }
        int length = ((header[0] & 0xFF) << 16) | ((header[1] & 0xFF) << 8) | (header[2] & 0xFF);
        byte[] payload = in.readNBytes(length);
        if (header[3] == 0x0 /* DATA */) {
          body += length;
          endStream |= (header[4] & 0x1) != 0;
        } else if (header[3] == 0x7 /* GOAWAY */) {
          lastGoawayStreamId = ((payload[0] & 0x7F) << 24) | ((payload[1] & 0xFF) << 16) | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
          goawayCodes.add(((payload[4] & 0xFF) << 24) | ((payload[5] & 0xFF) << 16) | ((payload[6] & 0xFF) << 8) | (payload[7] & 0xFF));
        }
      }

      assertEquals(body, size);
      assertTrue(endStream, "The response never ended");
      assertFalse(interrupted.get());
      assertFalse(goawayCodes.isEmpty(), "Expected a GOAWAY before the connection closed");
      assertTrue(goawayCodes.stream().allMatch(code -> code == 0x0), "Expected only GOAWAY(NO_ERROR), got " + goawayCodes);
      assertEquals(lastGoawayStreamId, 1);
      assertTrue(closed.get(5, TimeUnit.SECONDS) < 5_000);
    } finally {
      server.close();
    }
  }

  @Test
  public void close_interrupts_stream_past_shutdown_duration() throws Exception {
    // Use case: A handler still running when the shutdown duration runs out is interrupted so close() returns close to
    // that duration.
    var started = new CountDownLatch(1);
    var interrupted = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      started.countDown();
      try {
        Thread.sleep(30_000);
      } catch (InterruptedException e) {
        interrupted.countDown();
      }
      res.setStatus(200);
    };
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var server = makeServer("http", handler, listener).withShutdownDuration(Duration.ofMillis(500)).start();
    try (var sock = openH2CConnection(server.getActualPort())) {
      var out = sock.getOutputStream();
      byte[] request = {(byte) 0x82, (byte) 0x84, (byte) 0x86, (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'};
      writeFrameHeader(out, request.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1);
      out.write(request);
      out.flush();
      assertTrue(started.await(5, TimeUnit.SECONDS));

      long start = System.currentTimeMillis();
      server.close();
      long closeMillis = System.currentTimeMillis() - start;

      assertTrue(interrupted.await(5, TimeUnit.SECONDS), "The handler was never interrupted");
      assertTrue(closeMillis >= 400 && closeMillis < 3_000, "close() returned after [" + closeMillis + "] ms");
    } finally {
      server.close();
    }
  }

  @DataProvider
  public Object[][] refusedStreamEndings() {
    return new Object[][]{
        {false},
        {true}
    };
  }

  @Test(dataProvider = "refusedStreamEndings")
  public void close_ignores_rest_of_refused_stream(boolean trailers) throws Exception {
    // Use case: A request with a body opened after the shutdown began is refused and the rest of its frames are ignored
    // with their flow-control credit returned. The in-flight stream still gets its response, and the final GOAWAY
    // names it as the last stream.
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var handled = new AtomicInteger();
    HTTPHandler handler = (req, res) -> {
      handled.incrementAndGet();
      started.countDown();
      release.await();
      res.setStatus(200);
    };
    var server = makeServer("http", handler, sniffListener()).withHTTP2(h2 -> h2.withConnectionWindowSize(65_535))
                                                             .withShutdownDuration(Duration.ofSeconds(10))
                                                             .start();
    try (var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Open the in-flight stream and wait for its handler.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      assertTrue(started.await(5, TimeUnit.SECONDS));

      // Begin the shutdown and wait for its announcement.
      Thread.ofVirtual().start(server::close);
      assertEquals(readGoaway(in)[1], 0x0);

      // Open a new stream as a client that hasn't read the announcement yet would.
      assertRefusedStreamIsIgnored(sock, 3, trailers);

      // The in-flight stream finishes and the final GOAWAY covers only it.
      release.countDown();
      assertEquals(readUntilResponseHeaders(in), 1);
      int[] goaway = readGoaway(in);
      assertEquals(goaway[0], 1);
      assertEquals(goaway[1], 0x0);
      assertEquals(handled.get(), 1);
    } finally {
      release.countDown();
      server.close();
    }
  }

  @Test(dataProvider = "refusedStreamEndings")
  public void max_requests_drain_ignores_rest_of_refused_stream(boolean trailers) throws Exception {
    // Use case: A request with a body opened after the connection reached its request limit is refused and the rest of
    // its frames are ignored, and the last accepted stream still gets its response.
    int maxRequests = 10;
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var handled = new AtomicInteger();
    HTTPHandler handler = (req, res) -> {
      if (handled.incrementAndGet() == maxRequests) {
        started.countDown();
        release.await();
      }
      res.setStatus(200);
    };
    var server = makeServer("http", handler, sniffListener()).withHTTP2(h2 -> h2.withConnectionWindowSize(65_535))
                                                             .withMaxRequestsPerConnection(maxRequests)
                                                             .start();
    try (var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Complete every request but the last one the limit allows.
      int lastStreamId = maxRequests * 2 - 1;
      for (int streamId = 1; streamId < lastStreamId; streamId += 2) {
        writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, streamId);
        out.write(MINIMAL_HPACK_GET);
        out.flush();
        assertEquals(readUntilResponseHeaders(in), streamId);
      }

      // The last accepted stream reaches the limit and its handler blocks.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, lastStreamId);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      assertTrue(started.await(5, TimeUnit.SECONDS));
      int[] goaway = readGoaway(in);
      assertEquals(goaway[0], lastStreamId);
      assertEquals(goaway[1], 0x0);

      // Open a new stream as a client that hasn't read the GOAWAY yet would.
      assertRefusedStreamIsIgnored(sock, lastStreamId + 2, trailers);

      // The last accepted stream finishes.
      release.countDown();
      assertEquals(readUntilResponseHeaders(in), lastStreamId);
      assertEquals(handled.get(), maxRequests);
    } finally {
      release.countDown();
      server.close();
    }
  }

  /**
   * Sends a POST with a body on {@code streamId}, optionally ended by trailers, then a PING. Asserts the stream is
   * refused, the body's connection flow-control credit is returned, and the PING is answered, which proves the frames
   * after the refused HEADERS did not end the connection.
   */
  private void assertRefusedStreamIsIgnored(Socket sock, int streamId, boolean trailers) throws Exception {
    var out = sock.getOutputStream();
    var in = sock.getInputStream();

    // HEADERS without END_STREAM, then enough DATA to pass the connection window's replenish threshold.
    byte[] post = {(byte) 0x83, (byte) 0x84, (byte) 0x86, (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'};
    writeFrameHeader(out, post.length, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, streamId);
    out.write(post);
    int frames = 3;
    int frameSize = 16_384;
    for (int i = 0; i < frames; i++) {
      boolean last = i == frames - 1 && !trailers;
      writeFrameHeader(out, frameSize, 0x0 /* DATA */, last ? 0x1 /* END_STREAM */ : 0, streamId);
      out.write(new byte[frameSize]);
    }
    if (trailers) {
      byte[] trailer = {0x00, 0x01, 'x', 0x01, 'y'};
      writeFrameHeader(out, trailer.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, streamId);
      out.write(trailer);
    }
    writeFrameHeader(out, 8, 0x6 /* PING */, 0, 0);
    out.write(new byte[8]);
    out.flush();

    // Read until the PING is answered.
    int rstStreamCode = -1;
    long credit = 0;
    while (true) {
      int[] header = readFrameHeader(in);
      byte[] payload = in.readNBytes(header[3]);
      assertEquals(payload.length, header[3], "EOF while reading a frame payload");
      if (header[0] == 0x7) {
        fail("The connection failed with GOAWAY error code [" + goawayErrorCode(payload) + "]");
      } else if (header[0] == 0x3 && header[2] == streamId) {
        rstStreamCode = ByteBuffer.wrap(payload).getInt();
      } else if (header[0] == 0x8 && header[2] == 0) {
        credit += ByteBuffer.wrap(payload).getInt() & 0x7FFFFFFF;
      } else if (header[0] == 0x6 && (header[1] & 0x1) != 0) {
        break;
      }
    }

    assertEquals(rstStreamCode, 0x7 /* REFUSED_STREAM */);
    assertEquals(credit, (long) frames * frameSize);
  }
}
