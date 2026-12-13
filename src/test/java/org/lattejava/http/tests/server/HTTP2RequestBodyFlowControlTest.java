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
 * Flow control of an HTTP/2 request body (RFC 9113 §5.2, §6.9). The stream window is what holds a client back when a
 * handler is not reading its body: the connection's reader never waits on a handler, and credit for the stream returns
 * as the handler reads.
 * <p>
 * RFC 9113 leaves two things here to the implementation, and these tests pin what this server does. Other servers were
 * read from source for both.
 * <ul>
 *   <li>When stream credit is returned (§6.9.1 only says a receiver sends WINDOW_UPDATE as it consumes data). This
 *   server returns it when the handler reads, once half a window has been read, as Jetty, Netty, Undertow and nghttp2
 *   do; Go returns it on read past 4 KiB and Tomcat past 1 KiB. Envoy and nginx return it as data arrives.</li>
 *   <li>What happens to data a client sent before it had a smaller SETTINGS_INITIAL_WINDOW_SIZE (§6.9.3 allows
 *   accepting it or resetting the stream). This server accepts a default window of it and applies the smaller window
 *   when the client acknowledges the setting, as Netty and nghttp2 do. Go and Tomcat reset the stream, Jetty closes
 *   the connection and nginx refuses the stream.</li>
 * </ul>
 */
public class HTTP2RequestBodyFlowControlTest extends BaseHTTP2RawTest {
  private static final int ENHANCE_YOUR_CALM = 0xb;
  private static final int FLOW_CONTROL_ERROR = 0x3;
  private static final int NO_ERROR = 0x0;
  // A reader that waits on a handler holds a PING's answer back for seconds. One that doesn't answers in milliseconds,
  // and this leaves a slow machine a wide margin.
  private static final long PROMPT_MILLIS = 5_000;
  // The stream receive window the server advertises by default.
  private static final int STREAM_WINDOW = 65_535;

  @DataProvider
  public Object[][] acknowledgments() {
    // How many times the client acknowledges the server's settings.
    return new Object[][]{
        {1},
        {2}
    };
  }

  @DataProvider
  public Object[][] bodyEndings() {
    // Whether the client resets the stream instead of ending the body.
    return new Object[][]{
        {false},
        {true}
    };
  }

  @DataProvider
  public Object[][] earlyEndings() {
    // What the handler throws instead of answering, and the first byte of the response header block.
    return new Object[][]{
        {null, (byte) 0x88 /* :status 200 */},
        {new BadRequestException("Expected by the test"), (byte) 0x8C /* :status 400 */},
        {new IllegalStateException("Expected by the test"), (byte) 0x8E /* :status 500 */}
    };
  }

  @DataProvider
  public Object[][] windowSizes() {
    // The configured stream window, the length of the body, and the size of the DATA frames.
    return new Object[][]{
        {1, 64, 1},
        {1_000, 10_001, 300},
        {STREAM_WINDOW, 200_000, 16_384},
        {1 << 20, 3 << 20, 16_384}
    };
  }

  @Test
  public void burst_before_settings_acknowledgment_is_accepted() throws Exception {
    // Use case: A server is configured with a stream window below the protocol's default, and a client sends a whole
    // default window of body before it has the server's settings. The burst is accepted, and once the client
    // acknowledges the settings it finishes the upload within the smaller window.
    int window = 1_000;
    byte[] body = body(STREAM_WINDOW + 4 * window + 123);
    var read = new CountDownLatch(1);
    var received = new CompletableFuture<byte[]>();
    HTTPHandler handler = (req, res) -> {
      read.await();
      received.complete(req.getInputStream().readAllBytes());
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).withHTTP2(h2 -> h2.withInitialWindowSize(window)).start();
         var sock = new Socket("127.0.0.1", server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Open the connection and send a default window of body in the same flight, without reading anything first.
      out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      writeFrame(out, 0x4 /* SETTINGS */, 0, 0, new byte[0]);
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      for (int sent = 0; sent < STREAM_WINDOW; sent += 16_384) {
        writeFrame(out, 0x0 /* DATA */, 0, 1, Arrays.copyOfRange(body, sent, Math.min(sent + 16_384, STREAM_WINDOW)));
      }
      out.flush();

      // The server took all of it: no reset, no GOAWAY, and no credit while the handler has not read.
      assertNoFramesOn(framesUntilPingAck(sock), 1);

      // Acknowledge the server's settings. The client's window for the stream is now the configured one less what it
      // has already sent, so it has to wait for the handler to read before it may send again.
      writeFrame(out, 0x4 /* SETTINGS */, 0x1 /* ACK */, 0, new byte[0]);
      out.flush();
      int credit = window - STREAM_WINDOW;
      read.countDown();

      int sent = STREAM_WINDOW;
      while (sent < body.length) {
        while (credit <= 0) {
          out.flush();
          Frame frame = readFrame(in);
          assertNotGoaway(frame);
          if (frame.streamId() == 1) {
            assertEquals(frame.type(), 0x8 /* WINDOW_UPDATE */, "Unexpected frame with payload " + Arrays.toString(frame.payload()));
            credit += ByteBuffer.wrap(frame.payload()).getInt();
            assertTrue(credit <= window, "The stream's window grew to [" + credit + "]");
          }
        }

        int length = Math.min(Math.min(credit, 300), body.length - sent);
        writeFrame(out, 0x0 /* DATA */, sent + length == body.length ? 0x1 /* END_STREAM */ : 0, 1, Arrays.copyOfRange(body, sent, sent + length));
        sent += length;
        credit -= length;
      }
      out.flush();

      // The handler read the whole body and answered.
      assertEquals(received.get(30, TimeUnit.SECONDS), body);
      assertEquals(awaitFrameOn(in, 1, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
    } finally {
      read.countDown();
    }
  }

  @Test(groups = "timeouts")
  public void client_that_sits_on_its_credit_is_evicted() throws Exception {
    // Use case: A client spends its whole stream window at once, and every time the handler gives the credit back it
    // waits before spending all of it again. Its average rate is below the minimum read throughput, so the connection
    // is evicted, even though the client has no credit left at the end of each burst and every wait began with none.
    var reads = new LinkedBlockingQueue<Integer>();
    HTTPHandler handler = (req, res) -> {
      // Each burst is read into one array in one call, so all of its credit comes back at once.
      byte[] buffer = new byte[STREAM_WINDOW];
      while (true) {
        req.getInputStream().readNBytes(buffer, 0, reads.take());
      }
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      int credit = STREAM_WINDOW;

      Integer goawayCode = null;
      boolean closed = false;
      try {
        for (int round = 0; round < 6 && goawayCode == null; round++) {
          // Spend all the credit at once. The PING answer shows the server has taken it, so the server is now waiting
          // on a client that has no credit.
          int burst = credit;
          writeBody(out, 1, burst, 16_384);
          credit = 0;
          writeFrame(out, 0x6 /* PING */, 0, 0, new byte[8]);
          out.flush();

          // Only then does the handler read the burst, which gives all of the credit back.
          boolean reading = false;
          while (goawayCode == null && credit < STREAM_WINDOW) {
            Frame frame = readFrame(in);
            if (frame.type() == 0x7 /* GOAWAY */) {
              goawayCode = goawayErrorCode(frame.payload());
            } else if (frame.type() == 0x6 /* PING */ && !reading) {
              reads.add(burst);
              reading = true;
            } else if (frame.type() == 0x8 /* WINDOW_UPDATE */ && frame.streamId() == 1) {
              credit += ByteBuffer.wrap(frame.payload()).getInt();
            }
          }

          // Sit on the credit for longer than the read throughput delay. A server that checks late only takes more
          // rounds to evict, and the rounds allow for several checks.
          Thread.sleep(1_500);
        }
      } catch (SocketTimeoutException e) {
        // The server neither evicted the connection nor answered, which is not what this test is waiting for.
        throw e;
      } catch (IOException e) {
        // The server closed the connection: a plain close or reset when a burst races the eviction.
        closed = true;
      }

      assertTrue(closed || Integer.valueOf(ENHANCE_YOUR_CALM).equals(goawayCode),
          "Expected ENHANCE_YOUR_CALM or a plain close, got GOAWAY code [" + goawayCode + "]");
    }
  }

  @Test(groups = "timeouts")
  public void client_that_stalls_response_and_fills_request_window_is_evicted() throws Exception {
    // Use case: A client gives a handler no window to send its response in, fills the request's window while the
    // handler is held in that write, and then sends only PINGs. The connection is waiting on the client and not on the
    // handler, so it is evicted as a slow reader.
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      OutputStream body = res.getOutputStream();
      body.write(new byte[1_024]);
      body.flush();
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = new Socket("127.0.0.1", server.getActualPort())) {
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Open the connection with a stream window of zero for what the server sends.
      out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      writeFrame(out, 0x4 /* SETTINGS */, 0, 0, new byte[]{0, 0x4 /* INITIAL_WINDOW_SIZE */, 0, 0, 0, 0});

      // Fill the request's window. The handler is answering and never reads it.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      writeBody(out, 1, STREAM_WINDOW, 16_384);
      out.flush();

      // Send a PING whenever the server has been quiet for a while. The server checks for slow readers every two
      // seconds, so the deadline allows for several checks.
      sock.setSoTimeout(500);
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
      Integer goawayCode = null;
      boolean closed = false;
      try {
        while (goawayCode == null && System.nanoTime() < deadline) {
          try {
            Frame frame = readFrame(in);
            if (frame.type() == 0x7 /* GOAWAY */) {
              goawayCode = goawayErrorCode(frame.payload());
            }
          } catch (SocketTimeoutException e) {
            writeFrame(out, 0x6 /* PING */, 0, 0, new byte[8]);
            out.flush();
          }
        }
      } catch (IOException e) {
        // The server closed the connection: a plain close or reset when a PING races the eviction.
        closed = true;
      }

      assertTrue(closed || Integer.valueOf(ENHANCE_YOUR_CALM).equals(goawayCode),
          "Expected ENHANCE_YOUR_CALM or a plain close, got GOAWAY code [" + goawayCode + "]");
    }
  }

  @Test(groups = "timeouts")
  public void client_without_credit_is_not_evicted_as_slow_reader() throws Exception {
    // Use case: A client sends a window of body slower than the minimum read throughput and then has no credit left,
    // because the handler takes several seconds to answer and never reads. The client can't send while it waits, so the
    // connection is not evicted as a slow reader in that time: the client gets the response and another stream is served.
    var calls = new AtomicInteger();
    HTTPHandler handler = (req, res) -> {
      if (calls.incrementAndGet() == 1) {
        Thread.sleep(5_000);
      }
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Spend the window in two halves with a pause between them, which is a rate below the minimum.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      writeBody(out, 1, 32_000, 16_000);
      out.flush();
      Thread.sleep(600);
      writeBody(out, 1, STREAM_WINDOW - 32_000, 16_384);
      out.flush();

      // The server checks for slow readers every two seconds, so it looks at this connection at least twice while the
      // handler pauses. If it never looked in that time, this test would pass without having checked anything.
      assertEquals(awaitFrameOn(in, 1, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
      assertEquals(errorCode(awaitFrameOn(in, 1, 0x3 /* RST_STREAM */)), NO_ERROR);

      // Another stream is served.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 3, MINIMAL_HPACK_GET);
      out.flush();
      assertEquals(awaitFrameOn(in, 3, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
    }
  }

  @Test
  public void credit_never_exceeds_what_handler_read() throws Exception {
    // Use case: A client uploads several windows of body in frames of uneven sizes, some of them padded, to a handler
    // that reads in uneven amounts. The stream is never credited for more than the handler has asked to read plus the
    // padding sent, the client's window never grows past its size, and the handler gets every byte in order.
    byte[] body = body(5 * STREAM_WINDOW + 4_321);
    int[] frameSizes = {1, 700, 16_000, 3, 9_999, 255, 4_096};
    int[] readSizes = {1, 7, 4_096, 13, 33_333, 2, STREAM_WINDOW};
    var requested = new AtomicLong();
    var received = new CompletableFuture<byte[]>();
    HTTPHandler handler = (req, res) -> {
      var bytes = new ByteArrayOutputStream();
      InputStream in = req.getInputStream();
      byte[] buffer = new byte[STREAM_WINDOW];
      for (int i = 0; ; i++) {
        int length = readSizes[i % readSizes.length];
        requested.addAndGet(length);
        int read = in.read(buffer, 0, length);
        if (read == -1) {
          break;
        }
        bytes.write(buffer, 0, read);
      }
      received.complete(bytes.toByteArray());
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());

      int credit = STREAM_WINDOW;
      long credited = 0;
      long padded = 0;
      int sent = 0;
      for (int i = 0; sent < body.length; i++) {
        // Every third frame carries padding, which counts against the window and is never read.
        int padding = i % 3 == 2 ? 17 : -1;
        int overhead = padding + 1;
        while (credit <= overhead) {
          out.flush();
          Frame frame = readFrame(in);
          assertNotGoaway(frame);
          if (frame.streamId() == 1) {
            assertEquals(frame.type(), 0x8 /* WINDOW_UPDATE */, "Unexpected frame with payload " + Arrays.toString(frame.payload()));
            int increment = ByteBuffer.wrap(frame.payload()).getInt();
            credit += increment;
            credited += increment;
            assertTrue(credit <= STREAM_WINDOW, "The stream's window grew to [" + credit + "]");
            assertTrue(credited <= requested.get() + padded, "The stream was credited [" + credited + "] with [" +
                requested.get() + "] bytes asked for and [" + padded + "] bytes of padding");
          }
        }

        int length = Math.min(Math.min(credit - overhead, frameSizes[i % frameSizes.length]), body.length - sent);
        byte[] data = Arrays.copyOfRange(body, sent, sent + length);
        boolean last = sent + length == body.length;
        if (padding == -1) {
          writeFrame(out, 0x0 /* DATA */, last ? 0x1 /* END_STREAM */ : 0, 1, data);
        } else {
          byte[] payload = new byte[1 + length + padding];
          payload[0] = (byte) padding;
          System.arraycopy(data, 0, payload, 1, length);
          writeFrame(out, 0x0 /* DATA */, 0x8 /* PADDED */ | (last ? 0x1 /* END_STREAM */ : 0), 1, payload);
          padded += overhead;
        }
        sent += length;
        credit -= length + overhead;
      }
      out.flush();

      // The handler read the whole body and answered.
      assertEquals(received.get(30, TimeUnit.SECONDS), body);
      assertEquals(awaitFrameOn(in, 1, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
    }
  }

  @Test(dataProvider = "earlyEndings")
  public void early_response_with_unread_body_resets_stream_once(Exception failure, byte status) throws Exception {
    // Use case: A handler ends its stream without reading a body that fills the stream window: by answering, by
    // failing with a processing error, or by failing unexpectedly. The client gets the response and one
    // RST_STREAM(NO_ERROR), and the connection answers a PING at once and serves another stream.
    var calls = new AtomicInteger();
    var respond = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      if (calls.incrementAndGet() == 1) {
        respond.await();
        if (failure != null) {
          throw failure;
        }
      }
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Fill the window of a stream whose handler is not reading. The PING answer shows the server has taken all of it.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      writeBody(out, 1, STREAM_WINDOW, 1_024);
      out.flush();
      assertNoFramesOn(framesUntilPingAck(sock), 1);

      // The handler ends the stream: the response arrives, then the reset that stops the upload.
      respond.countDown();
      Frame response = awaitFrameOn(in, 1, 0x1 /* HEADERS */);
      assertEquals(response.payload()[0], status);
      Frame reset = awaitFrameOn(in, 1, 0x3 /* RST_STREAM */);
      assertEquals(errorCode(reset), NO_ERROR);

      // The reader is not held by the body nobody read, and no second reset follows the first.
      long start = System.nanoTime();
      List<Frame> beforeAck = framesUntilPingAck(sock);
      long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      assertNoFramesOn(beforeAck, 1);
      assertTrue(elapsedMillis < PROMPT_MILLIS, "The PING was answered after [" + elapsedMillis + "] ms");

      // Another stream is served.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 3, MINIMAL_HPACK_GET);
      out.flush();
      assertEquals(awaitFrameOn(in, 3, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
    } finally {
      respond.countDown();
    }
  }

  @Test(groups = "timeouts")
  public void handler_that_never_reads_is_hit_by_processing_timeout() throws Exception {
    // Use case: A handler neither reads a body that fills the stream window nor answers. Nothing holds the connection's
    // reader, and nothing counts as progress, so the connection is evicted once the processing timeout passes.
    var release = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> release.await();
    try (var server = makeServer("http", handler, sniffListener())
        .withProcessingTimeoutDuration(Duration.ofSeconds(2)).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(15_000);
      var out = sock.getOutputStream();
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      writeBody(out, 1, STREAM_WINDOW, 16_384);
      out.flush();

      long start = System.currentTimeMillis();
      int code = readUntilGoaway(sock.getInputStream());
      long elapsed = System.currentTimeMillis() - start;
      assertTrue(code == ENHANCE_YOUR_CALM || code == -1, "Expected ENHANCE_YOUR_CALM or a plain close, got GOAWAY code [" + code + "]");
      // The lower bound shows it was the processing timeout. The upper one only allows for a server that checks late.
      assertTrue(elapsed >= 1_500 && elapsed < 13_000, "The eviction landed at [" + elapsed + "] ms");
    } finally {
      release.countDown();
    }
  }

  @Test(dataProvider = "bodyEndings")
  public void no_stream_credit_after_body_ends(boolean reset) throws Exception {
    // Use case: A handler reads a whole window of body only after the client ended the body or reset the stream. The
    // client can send nothing more on the stream, so no WINDOW_UPDATE is sent for it.
    var read = new CountDownLatch(1);
    var outcome = new CompletableFuture<Object>();
    HTTPHandler handler = (req, res) -> {
      read.await();
      try {
        outcome.complete(req.getInputStream().readAllBytes().length);
      } catch (IOException e) {
        outcome.complete(e);
        throw e;
      }
      res.setStatus(200);
    };
    // The write floor is off: the PING answered while the response is pending would start its clock, and this test is
    // not about how long the handler takes.
    try (var server = makeServer("http", handler, sniffListener()).withMinimumWriteThroughput(-1).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();

      // Send a full window, then end the body or reset the stream.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      writeBody(out, 1, STREAM_WINDOW, 16_384);
      if (reset) {
        writeFrame(out, 0x3 /* RST_STREAM */, 0, 1, new byte[]{0, 0, 0, 0x8 /* CANCEL */});
      } else {
        writeFrame(out, 0x0 /* DATA */, 0x1 /* END_STREAM */, 1, new byte[0]);
      }
      out.flush();
      assertNoFramesOn(framesUntilPingAck(sock), 1);

      // The handler reads: the whole body when it ended, a failure when the stream was reset.
      read.countDown();
      Object result = outcome.get(30, TimeUnit.SECONDS);
      if (reset) {
        assertTrue(result instanceof EOFException, String.valueOf(result));
        assertEquals(((EOFException) result).getMessage(), "The HTTP/2 stream was reset before the end of the request body.");
      } else {
        assertEquals(result, STREAM_WINDOW);
      }

      // The only frames on the stream are the response to the body that ended.
      for (Frame frame : framesUntilPingAck(sock)) {
        if (frame.streamId() == 1) {
          assertFalse(reset, "Unexpected frame of type [" + frame.type() + "] on a stream the client reset");
          assertNotEquals(frame.type(), 0x8 /* WINDOW_UPDATE */, "Credit was returned for a body that had ended");
        }
      }
    } finally {
      read.countDown();
    }
  }

  @Test
  public void padding_only_frames_earn_credit_while_handler_waits() throws Exception {
    // Use case: A handler is waiting for body data and the client sends DATA frames that are all padding. Padding
    // spends the stream window and is never read, so its credit is returned while the handler waits, and the client can
    // go on to send several windows of it and then the body.
    int window = 1_024;
    var received = new CompletableFuture<Integer>();
    HTTPHandler handler = (req, res) -> {
      received.complete(req.getInputStream().readAllBytes().length);
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).withHTTP2(h2 -> h2.withInitialWindowSize(window)).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());

      // Three windows of frames with no data: one byte for the pad length and the rest padding.
      // Then the body, in a last frame that needs credit like the others.
      byte[] padding = new byte[256];
      padding[0] = (byte) 255;
      byte[] body = new byte[5];
      int frames = 3 * window / padding.length;
      int credit = window;
      for (int i = 0; i <= frames; i++) {
        int needed = i < frames ? padding.length : body.length;
        while (credit < needed) {
          out.flush();
          Frame frame = readFrame(in);
          assertNotGoaway(frame);
          if (frame.streamId() == 1) {
            assertEquals(frame.type(), 0x8 /* WINDOW_UPDATE */, "Unexpected frame with payload " + Arrays.toString(frame.payload()));
            credit += ByteBuffer.wrap(frame.payload()).getInt();
            assertTrue(credit <= window, "The stream's window grew to [" + credit + "]");
          }
        }

        if (i < frames) {
          writeFrame(out, 0x0 /* DATA */, 0x8 /* PADDED */, 1, padding);
        } else {
          writeFrame(out, 0x0 /* DATA */, 0x1 /* END_STREAM */, 1, body);
        }
        credit -= needed;
      }
      out.flush();

      // The body itself is all the handler reads.
      assertEquals(received.get(30, TimeUnit.SECONDS), Integer.valueOf(body.length));
      assertEquals(awaitFrameOn(in, 1, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
    }
  }

  @Test
  public void second_stream_uploads_while_first_stream_window_is_closed() throws Exception {
    // Use case: One stream's window is spent on a body its handler is not reading, and a second stream on the
    // connection uploads several windows to a handler that reads. The second completes at once, and the first once its
    // handler reads.
    byte[] body = body(3 * STREAM_WINDOW + 17);
    var calls = new AtomicInteger();
    var release = new CountDownLatch(1);
    var first = new CompletableFuture<Integer>();
    var second = new CompletableFuture<byte[]>();
    HTTPHandler handler = (req, res) -> {
      if (calls.incrementAndGet() == 1) {
        release.await();
        first.complete(req.getInputStream().readAllBytes().length);
      } else {
        second.complete(req.getInputStream().readAllBytes());
      }
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Spend the first stream's window. The PING answer shows its handler was called first.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      writeBody(out, 1, STREAM_WINDOW, 16_384);
      out.flush();
      assertNoFramesOn(framesUntilPingAck(sock), 1);

      // The second stream uploads and is answered.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 3, post());
      upload(sock, 3, body, STREAM_WINDOW, 16_384);
      assertEquals(second.get(30, TimeUnit.SECONDS), body);
      assertEquals(awaitFrameOn(in, 3, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);

      // The first stream was left alone, and completes once its handler reads.
      writeFrame(out, 0x0 /* DATA */, 0x1 /* END_STREAM */, 1, new byte[0]);
      out.flush();
      release.countDown();
      assertEquals(first.get(30, TimeUnit.SECONDS), Integer.valueOf(STREAM_WINDOW));
      assertEquals(awaitFrameOn(in, 1, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
    } finally {
      release.countDown();
    }
  }

  @Test(groups = "timeouts")
  public void slow_handler_reading_multi_window_upload_is_not_evicted() throws Exception {
    // Use case: A client uploads as fast as stream credit allows to a handler that pauses between reads for longer than
    // the read throughput delay, sends a PING while it waits for credit, and holds its last frame back for a few seconds
    // with credit in hand. The time it spent waiting for credit is not counted against it, so the connection is not
    // evicted as a slow reader, and the upload completes.
    byte[] body = body(2 * STREAM_WINDOW + 1_024);
    var received = new CompletableFuture<byte[]>();
    HTTPHandler handler = (req, res) -> {
      var bytes = new ByteArrayOutputStream();
      InputStream in = req.getInputStream();
      while (true) {
        byte[] part = in.readNBytes(STREAM_WINDOW);
        if (part.length == 0) {
          break;
        }
        bytes.write(part);
        Thread.sleep(2_500);
      }
      received.complete(bytes.toByteArray());
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());

      // The handler reads the first window at once and pauses, so the second window is the one that waits on it.
      int credit = upload(sock, 1, Arrays.copyOf(body, 2 * STREAM_WINDOW), STREAM_WINDOW, 16_384, false);

      // A PING arrives while the client has no credit and the handler is still pausing. If the PING were late and
      // arrived after the pause, this test would pass without having checked that the wait for it is not counted.
      Thread.sleep(1_200);
      for (Frame frame : framesUntilPingAck(sock)) {
        credit += creditOn(frame, 1);
      }

      // The handler reads the second window, and the client then has credit it does not use for a while. The server
      // checks for slow readers every two seconds, so it looks at this connection at least twice in that time.
      while (credit < 1_024) {
        Frame frame = readFrame(in);
        assertNotGoaway(frame);
        credit += creditOn(frame, 1);
      }
      Thread.sleep(4_500);
      writeFrame(out, 0x0 /* DATA */, 0x1 /* END_STREAM */, 1, Arrays.copyOfRange(body, 2 * STREAM_WINDOW, body.length));
      out.flush();

      // The handler read the whole body and answered.
      assertEquals(received.get(30, TimeUnit.SECONDS), body);
      assertEquals(awaitFrameOn(in, 1, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
    }
  }

  @Test(groups = "timeouts")
  public void steadily_reading_handler_is_not_hit_by_processing_timeout() throws Exception {
    // Use case: A whole body arrives at once and its handler reads it a little at a time, taking more than twice the
    // processing timeout, with no frame sent in either direction meanwhile. Each read is progress, so the connection is
    // not evicted and the handler answers.
    byte[] body = body(56 * 1_024);
    var received = new CompletableFuture<byte[]>();
    HTTPHandler handler = (req, res) -> {
      var bytes = new ByteArrayOutputStream();
      InputStream in = req.getInputStream();
      byte[] piece = new byte[2 * 1_024];
      int read;
      while ((read = in.read(piece)) != -1) {
        bytes.write(piece, 0, read);
        Thread.sleep(250);
      }
      received.complete(bytes.toByteArray());
      res.setStatus(200);
    };
    // The reads are a quarter of a second apart against a timeout of three seconds, and they go on for four seconds
    // past the timeout, so the server checks at least twice in that time.
    try (var server = makeServer("http", handler, sniffListener())
        .withProcessingTimeoutDuration(Duration.ofSeconds(3)).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(15_000);
      var out = sock.getOutputStream();
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      upload(sock, 1, body, STREAM_WINDOW, 16_384);

      assertEquals(awaitFrameOn(sock.getInputStream(), 1, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
      assertEquals(received.get(30, TimeUnit.SECONDS), body);
    }
  }

  @Test
  public void stream_window_is_restored_as_handler_reads() throws Exception {
    // Use case: Credit for a stream's window comes back when the handler reads the body, not when the body arrives. A
    // full window the handler has not read earns no WINDOW_UPDATE, and once it is read the client may send exactly the
    // credit it was given back.
    var read = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    var consumed = new CompletableFuture<Integer>();
    HTTPHandler handler = (req, res) -> {
      read.await();
      consumed.complete(req.getInputStream().readNBytes(STREAM_WINDOW).length);
      finish.await();
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();

      // Send a full window in a few large frames. The PING answer shows the server has taken all of it.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      writeBody(out, 1, STREAM_WINDOW, 16_384);
      out.flush();
      assertNoFramesOn(framesUntilPingAck(sock), 1);

      // The handler reads the whole window, and the credit follows.
      read.countDown();
      assertEquals(consumed.get(30, TimeUnit.SECONDS), Integer.valueOf(STREAM_WINDOW));
      int credit = 0;
      for (Frame frame : framesUntilPingAck(sock)) {
        if (frame.streamId() == 1) {
          assertEquals(frame.type(), 0x8 /* WINDOW_UPDATE */);
          credit += ByteBuffer.wrap(frame.payload()).getInt();
        }
      }
      assertTrue(credit >= STREAM_WINDOW / 2 && credit <= STREAM_WINDOW, "The stream was credited [" + credit + "]");

      // The client may send what it was credited and not a byte more.
      writeBody(out, 1, credit, 16_384);
      out.flush();
      assertNoFramesOn(framesUntilPingAck(sock), 1);
      writeBody(out, 1, 1, 1);
      out.flush();
      assertEquals(errorCode(awaitFrameOn(sock.getInputStream(), 1, 0x3 /* RST_STREAM */)), FLOW_CONTROL_ERROR);
    } finally {
      read.countDown();
      finish.countDown();
    }
  }

  @Test(dataProvider = "acknowledgments")
  public void stream_window_shrinks_when_settings_are_acknowledged(int acknowledgments) throws Exception {
    // Use case: A client sends more than a stream window configured below the protocol's default before it has the
    // server's settings, which is accepted, and then acknowledges them once or twice. From the first acknowledgment on
    // the configured window applies to the stream: once the handler has read the excess, the client can send exactly
    // that window and one more byte overruns it.
    var finish = new CountDownLatch(1);
    var read = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      release.await();
      req.getInputStream().readNBytes(30_001);
      read.countDown();
      finish.await();
    };
    try (var server = makeServer("http", handler, sniffListener()).withHTTP2(h2 -> h2.withInitialWindowSize(1_000)).start();
         var sock = new Socket("127.0.0.1", server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();

      // Open the connection and send less than a default window of body, without acknowledging the server's settings.
      out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      writeFrame(out, 0x4 /* SETTINGS */, 0, 0, new byte[0]);
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      writeBody(out, 1, 30_000, 10_000);
      out.flush();
      assertNoFramesOn(framesUntilPingAck(sock), 1);

      // Before the acknowledgment the stream still has room for a byte.
      writeBody(out, 1, 1, 1);
      out.flush();
      assertNoFramesOn(framesUntilPingAck(sock), 1);

      // The acknowledgment leaves the stream over its window by what was sent early. The handler reads that, and the
      // credit for it leaves the client with the configured window, less any credit the server is still holding.
      for (int i = 0; i < acknowledgments; i++) {
        writeFrame(out, 0x4 /* SETTINGS */, 0x1 /* ACK */, 0, new byte[0]);
      }
      out.flush();
      release.countDown();
      assertTrue(read.await(10, TimeUnit.SECONDS));
      int credit = 0;
      for (Frame frame : framesUntilPingAck(sock)) {
        credit += creditOn(frame, 1);
      }
      int room = 1_000 - 30_001 + credit;
      assertTrue(room > 500 && room <= 1_000, "The client's window is [" + room + "]");

      // The stream takes all of that window.
      writeBody(out, 1, room, 16_384);
      out.flush();
      assertNoFramesOn(framesUntilPingAck(sock), 1);

      // It has no room for another byte.
      writeBody(out, 1, 1, 1);
      out.flush();
      assertEquals(errorCode(awaitFrameOn(sock.getInputStream(), 1, 0x3 /* RST_STREAM */)), FLOW_CONTROL_ERROR);
    } finally {
      release.countDown();
      finish.countDown();
    }
  }

  @Test
  public void unread_body_does_not_hold_up_connection() throws Exception {
    // Use case: A client sends as much body as the stream window allows, in small frames, to a handler that never reads
    // it. The connection answers a PING and serves another stream at once, the stream is not reset, and its window
    // stays closed.
    var release = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      if (req.getMethod().is(HTTPMethod.POST)) {
        release.await();
      }
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Use up the stream window.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      writeBody(out, 1, STREAM_WINDOW, 1_024);
      out.flush();

      // The PING is answered at once, with no reset and no credit for the stream before the answer.
      long start = System.nanoTime();
      List<Frame> beforeAck = framesUntilPingAck(sock);
      long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      assertNoFramesOn(beforeAck, 1);
      assertTrue(elapsedMillis < PROMPT_MILLIS, "The PING was answered after [" + elapsedMillis + "] ms");

      // Another stream is served.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 3, MINIMAL_HPACK_GET);
      out.flush();
      assertEquals(awaitFrameOn(in, 3, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);

      // The window is still closed: one more byte overruns it.
      writeBody(out, 1, 1, 1);
      out.flush();
      assertEquals(errorCode(awaitFrameOn(in, 1, 0x3 /* RST_STREAM */)), FLOW_CONTROL_ERROR);
    } finally {
      release.countDown();
    }
  }

  @Test
  public void unread_streams_beyond_connection_window_do_not_stall_connection() throws Exception {
    // Use case: Several streams each have a full window of body their handlers are not reading, and together they hold
    // more than the connection window. The connection window is reopened as data arrives, so every one of them is
    // accepted, and the connection still answers a PING and serves another stream.
    var release = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      if (req.getMethod().is(HTTPMethod.POST)) {
        release.await();
      }
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).withHTTP2(h2 -> h2.withConnectionWindowSize(STREAM_WINDOW)).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Three stream windows of unread body against a connection window the size of one. The PING answer after each
      // shows the server took it, and sent nothing on any stream.
      for (int streamId = 1; streamId <= 5; streamId += 2) {
        writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, streamId, post());
        writeBody(out, streamId, STREAM_WINDOW, 16_384);
        out.flush();
        for (Frame frame : framesUntilPingAck(sock)) {
          assertEquals(frame.streamId(), 0, "Unexpected frame of type [" + frame.type() + "] on stream [" + frame.streamId() + "]");
        }
      }

      // Another stream is served.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 7, MINIMAL_HPACK_GET);
      out.flush();
      assertEquals(awaitFrameOn(in, 7, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
    } finally {
      release.countDown();
    }
  }

  @Test(dataProvider = "windowSizes")
  public void upload_completes_at_window_size(int window, int length, int frameSize) throws Exception {
    // Use case: With the stream window set to the smallest size, an uneven size, the default and a large one, a client
    // that sends only what the window allows uploads a body many windows long, and the handler gets every byte in
    // order.
    byte[] body = body(length);
    var received = new CompletableFuture<byte[]>();
    HTTPHandler handler = (req, res) -> {
      received.complete(req.getInputStream().readAllBytes());
      res.setStatus(200);
    };
    // The read floor is off: a body sent a byte at a time, each byte waiting for its credit, is slower than the floor.
    try (var server = makeServer("http", handler, sniffListener()).withHTTP2(h2 -> h2.withInitialWindowSize(window))
        .withMinimumReadThroughput(-1).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      upload(sock, 1, body, window, frameSize);

      assertEquals(received.get(30, TimeUnit.SECONDS), body);
      assertEquals(awaitFrameOn(sock.getInputStream(), 1, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
    }
  }

  @Test
  public void upload_larger_than_stream_window_completes_with_slow_handler() throws Exception {
    // Use case: A client that sends only what the stream window allows uploads a body several windows long to a handler
    // that pauses between reads. The handler gets every byte in order and the stream is never reset.
    byte[] body = body(3 * STREAM_WINDOW);
    var received = new CompletableFuture<byte[]>();
    HTTPHandler handler = (req, res) -> {
      var bytes = new ByteArrayOutputStream();
      InputStream in = req.getInputStream();
      while (true) {
        Thread.sleep(300);
        byte[] part = in.readNBytes(STREAM_WINDOW);
        if (part.length == 0) {
          break;
        }
        bytes.write(part);
      }
      received.complete(bytes.toByteArray());
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());

      // The body is smaller than the connection window, so only the stream window can hold the client back.
      upload(sock, 1, body, STREAM_WINDOW, 1_024);

      // The handler read the whole body and answered.
      assertEquals(received.get(30, TimeUnit.SECONDS), body);
      assertEquals(awaitFrameOn(sock.getInputStream(), 1, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
    }
  }

  /** Fails if any of {@code frames} is on {@code streamId}. */
  private static void assertNoFramesOn(List<Frame> frames, int streamId) {
    for (Frame frame : frames) {
      assertNotEquals(frame.streamId(), streamId, "Unexpected frame of type [" + frame.type() + "] on stream [" +
          streamId + "] with payload " + Arrays.toString(frame.payload()));
    }
  }

  private static void assertNotGoaway(Frame frame) {
    if (frame.type() == 0x7) {
      fail("Unexpected GOAWAY with error code [" + goawayErrorCode(frame.payload()) + "]");
    }
  }

  /** Builds a body whose bytes show their position, so that a byte out of order is noticed. */
  private static byte[] body(int length) {
    byte[] body = new byte[length];
    for (int i = 0; i < length; i++) {
      body[i] = (byte) (i % 251);
    }
    return body;
  }

  /**
   * Returns the credit {@code frame} gives {@code streamId}: the increment of a WINDOW_UPDATE on it, and 0 for a frame
   * on another stream. Fails on any other frame on the stream.
   */
  private static int creditOn(Frame frame, int streamId) {
    if (frame.streamId() != streamId) {
      return 0;
    }

    assertEquals(frame.type(), 0x8 /* WINDOW_UPDATE */, "Unexpected frame with payload " + Arrays.toString(frame.payload()));
    return ByteBuffer.wrap(frame.payload()).getInt();
  }

  /** Decodes the error code of an RST_STREAM frame. */
  private static int errorCode(Frame reset) {
    return ByteBuffer.wrap(reset.payload()).getInt();
  }

  /** Builds the HPACK block of a minimal POST without a content-length. */
  private static byte[] post() {
    byte[] block = MINIMAL_HPACK_GET.clone();
    block[0] = (byte) 0x83; // :method POST
    return block;
  }

  /**
   * Reads frames until one of {@code type} arrives on {@code streamId} and returns it. Fails on a GOAWAY, and on an
   * RST_STREAM on that stream when that is not the awaited type.
   */
  private Frame awaitFrameOn(InputStream in, int streamId, int type) throws Exception {
    while (true) {
      Frame frame = readFrame(in);
      assertNotGoaway(frame);
      if (frame.streamId() == streamId && frame.type() == type) {
        return frame;
      }
      if (frame.streamId() == streamId && frame.type() == 0x3) {
        fail("Unexpected RST_STREAM on stream [" + streamId + "] with error code [" + errorCode(frame) + "]");
      }
    }
  }

  /** Sends a PING and returns every frame the server sent before it answered. Fails on a GOAWAY. */
  private List<Frame> framesUntilPingAck(Socket sock) throws Exception {
    var out = sock.getOutputStream();
    writeFrame(out, 0x6 /* PING */, 0, 0, new byte[8]);
    out.flush();

    var frames = new ArrayList<Frame>();
    while (true) {
      Frame frame = readFrame(sock.getInputStream());
      assertNotGoaway(frame);
      if (frame.type() == 0x6 && (frame.flags() & 0x1 /* ACK */) != 0) {
        return frames;
      }
      frames.add(frame);
    }
  }

  /** Reads one frame. Throws an EOFException when the server has closed the connection. */
  private Frame readFrame(InputStream in) throws IOException {
    byte[] header = in.readNBytes(9);
    if (header.length < 9) {
      throw new EOFException("The server closed the connection");
    }

    ByteBuffer buffer = ByteBuffer.wrap(header);
    int length = ((buffer.get() & 0xFF) << 16) | (buffer.getShort() & 0xFFFF);
    int type = buffer.get() & 0xFF;
    int flags = buffer.get() & 0xFF;
    int streamId = buffer.getInt() & 0x7FFFFFFF;
    byte[] payload = in.readNBytes(length);
    if (payload.length < length) {
      throw new EOFException("The server closed the connection");
    }
    return new Frame(type, flags, streamId, payload);
  }

  /** Uploads all of {@code body} and ends the stream. See {@link #upload(Socket, int, byte[], int, int, boolean)}. */
  private void upload(Socket sock, int streamId, byte[] body, int window, int frameSize) throws Exception {
    upload(sock, streamId, body, window, frameSize, true);
  }

  /**
   * Uploads {@code body} on {@code streamId} the way a client that honours flow control does: in DATA frames of at most
   * {@code frameSize} bytes, never sending more than the stream's {@code window} allows, and waiting for a
   * WINDOW_UPDATE on the stream whenever the window is spent. Fails on a GOAWAY, on any other frame on the stream, and
   * if the window ever grows past its size.
   *
   * @return The credit the client is left with.
   */
  private int upload(Socket sock, int streamId, byte[] body, int window, int frameSize, boolean endStream) throws Exception {
    var out = sock.getOutputStream();
    var in = sock.getInputStream();
    int credit = window;
    int sent = 0;
    while (sent < body.length) {
      while (credit == 0) {
        out.flush();
        Frame frame = readFrame(in);
        assertNotGoaway(frame);
        credit += creditOn(frame, streamId);
        assertTrue(credit <= window, "The stream's window grew to [" + credit + "]");
      }

      int length = Math.min(Math.min(credit, frameSize), body.length - sent);
      boolean last = endStream && sent + length == body.length;
      writeFrame(out, 0x0 /* DATA */, last ? 0x1 /* END_STREAM */ : 0, streamId, Arrays.copyOfRange(body, sent, sent + length));
      sent += length;
      credit -= length;
    }
    out.flush();
    return credit;
  }

  /** Writes {@code length} bytes of body on {@code streamId} as DATA frames of at most {@code frameSize} bytes. */
  private void writeBody(OutputStream out, int streamId, int length, int frameSize) throws Exception {
    for (int sent = 0; sent < length; sent += frameSize) {
      writeFrame(out, 0x0 /* DATA */, 0, streamId, new byte[Math.min(frameSize, length - sent)]);
    }
  }

  private record Frame(int type, int flags, int streamId, byte[] payload) {
  }
}
