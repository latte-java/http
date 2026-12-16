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
 * DoS-class security tests for HTTP/2 rate limiting. Each test exercises one per-frame-type rate-limit check and
 * asserts that the server responds with {@code GOAWAY(ENHANCE_YOUR_CALM)} (error code {@code 0xb}) when the threshold
 * is exceeded.
 *
 * <p>All tests use raw sockets over h2c prior-knowledge. The {@code openH2CConnection} helper establishes a
 * compliant handshake, and the {@code readUntilGoaway} helper drains frames until GOAWAY arrives.
 *
 * <p>Each guard also has a boundary test against a small configured threshold: exactly the maximum number of frames in
 * the window is served, and one more trips the guard. The empty-DATA flood is sent on an open stream whose handler
 * waits for a body that never ends.
 *
 * @author Daniel DeGroff
 */
public class HTTP2SecurityTest extends BaseHTTP2RawTest {
  /** The small rate-limit threshold the boundary tests configure. */
  private static final int MAX = 5;

  @Test
  public void continuation_flood_triggers_goaway() throws Exception {
    // CVE-2024-27316: many CONTINUATION frames whose cumulative size exceeds MAX_HEADER_LIST_SIZE.
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (req, res) -> res.setStatus(200);
    var server = makeServer("http", handler, listener);
    // Set a small MAX_HEADER_LIST_SIZE so the test triggers quickly with modest data.
    server.configuration().withMaxRequestHeaderSize(2048);
    try (var ignored = server.start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        // HEADERS with no END_HEADERS — 1024 bytes of header block fragment, no flags.
        writeFrameHeader(out, 1024, 0x1, 0x0, 1);
        out.write(new byte[1024]);
        // CONTINUATION frames: each 1024 bytes, no END_HEADERS — cumulative total quickly exceeds 2048.
        for (int i = 0; i < 5; i++) {
          writeFrameHeader(out, 1024, 0x9, 0, 1);
          out.write(new byte[1024]);
        }
        out.flush();
        sock.setSoTimeout(5000);
        int errorCode = readUntilGoaway(sock.getInputStream());
        assertEquals(errorCode, 0xb, "Expected GOAWAY(ENHANCE_YOUR_CALM=0xb), got: " + errorCode);
      }
    }
  }

  @Test(dataProvider = "continuationFrameLimits")
  public void empty_continuation_flood_triggers_goaway_at_boundary(Integer maxRequestHeaderSize, int limit)
      throws Exception {
    // Use case: A request whose header block is spread over as many CONTINUATION frames as the request header size
    // allows is served. One empty frame more closes the connection with GOAWAY(ENHANCE_YOUR_CALM), and that request
    // never reaches the handler.
    var handlerCalls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handlerCalls.incrementAndGet();
      res.setStatus(200);
    };
    var server = makeServer("http", handler, sniffListener());
    if (maxRequestHeaderSize != null) {
      server.configuration().withMaxRequestHeaderSize(maxRequestHeaderSize);
    }

    try (var ignored = server.start()) {
      // A block that ends on the last frame the limit allows is served.
      try (var sock = openH2CConnection(server.getActualPort())) {
        sock.setSoTimeout(5000);
        var out = sock.getOutputStream();
        writeFrame(out, 0x1 /* HEADERS */, 0x1 /* END_STREAM */, 1, MINIMAL_HPACK_GET);
        for (int i = 1; i <= limit; i++) {
          writeFrameHeader(out, 0, 0x9 /* CONTINUATION */, i == limit ? 0x4 /* END_HEADERS */ : 0, 1);
        }
        out.flush();
        assertEquals(readUntilResponseHeaders(sock.getInputStream()), 1);
        assertEquals(handlerCalls.get(), 1);
      }

      // A block that is still open one frame past the limit ends the connection.
      try (var sock = openH2CConnection(server.getActualPort())) {
        sock.setSoTimeout(5000);
        var out = sock.getOutputStream();
        writeFrame(out, 0x1 /* HEADERS */, 0x1 /* END_STREAM */, 1, MINIMAL_HPACK_GET);
        for (int i = 1; i <= limit + 1; i++) {
          writeFrameHeader(out, 0, 0x9 /* CONTINUATION */, 0, 1);
        }
        out.flush();
        assertEquals(readGoaway(sock.getInputStream())[1], HTTP2ErrorCode.ENHANCE_YOUR_CALM.value);
        assertEquals(handlerCalls.get(), 1);
      }
    }
  }

  @DataProvider
  public Object[][] continuationFrameLimits() {
    return new Object[][]{
        // The request header size, or null for the server's default, and the CONTINUATION frames it allows
        {null, 16},
        {2048, 8},
        {512 * 1024, 40}
    };
  }

  /**
   * RFC 7541 §2.1 — HPACK index 0 is invalid. RFC 9113 §4.3 — HPACK malformations are connection errors with code
   * COMPRESSION_ERROR. Locks in the specific error-code mapping; the Task 3 "any GOAWAY" safety net stays in place as a
   * backstop for genuinely unhandled exceptions.
   */
  @Test
  public void hpack_index_zero_yields_goaway_compression_error() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (req, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        // HEADERS payload = 0x80 (indexed header field, index 0 — invalid per RFC 7541 §2.1).
        writeFrameHeader(out, 1, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1);
        out.write(new byte[]{(byte) 0x80});
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilGoaway(sock.getInputStream());
        assertEquals(errorCode, 0x9, "Expected GOAWAY(COMPRESSION_ERROR=0x9); got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.1.2.6 — an unparseable content-length is a stream error of type PROTOCOL_ERROR (the negative case is
   * {@link #negative_content_length_yields_rst_stream_protocol_error()}).
   * nghttp2, Caddy, and Apache Traffic Server all treat this consistently. Previously was silently ignored, letting the
   * handler run with {@code declaredContentLength == -1} which disabled DATA-frame overflow protection.
   */
  @Test
  public void malformed_content_length_yields_rst_stream_protocol_error() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (req, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        // POST with content-length: "abc". HPACK encoding:
        //   :method POST       (static idx 3)
        //   :path /            (static idx 4)
        //   :scheme http       (static idx 6)
        //   :authority localhost (literal-with-indexing, name idx 1)
        //   content-length abc (literal-with-indexing, name idx 28 [content-length], value "abc")
        byte[] headers = new byte[]{
            (byte) 0x83,
            (byte) 0x84,
            (byte) 0x86,
            (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't',
            (byte) 0x5c, 0x03, 'a', 'b', 'c'
        };
        writeFrameHeader(out, headers.length, 0x1, 0x4, 1); // HEADERS, END_HEADERS, no END_STREAM
        out.write(headers);
        out.flush();

        sock.setSoTimeout(5000);
        var in = sock.getInputStream();
        int rstStreamErrorCode = -1;
        while (rstStreamErrorCode == -1) {
          byte[] hdr = in.readNBytes(9);
          if (hdr.length < 9) {
            break;
          }
          int len = ((hdr[0] & 0xFF) << 16) | ((hdr[1] & 0xFF) << 8) | (hdr[2] & 0xFF);
          int type = hdr[3] & 0xFF;
          byte[] payload = in.readNBytes(len);
          if (payload.length < len) {
            break;
          }
          if (type == 0x3 && payload.length >= 4) {
            // RST_STREAM: 4-byte error code.
            rstStreamErrorCode = ((payload[0] & 0xFF) << 24) | ((payload[1] & 0xFF) << 16)
                | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
          }
        }
        assertEquals(rstStreamErrorCode, HTTP2ErrorCode.PROTOCOL_ERROR.value,
            "Expected RST_STREAM(PROTOCOL_ERROR=" + HTTP2ErrorCode.PROTOCOL_ERROR.value + "); got [" + rstStreamErrorCode + "]");
      }
    }
  }

  @Test
  public void ping_flood_triggers_goaway() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (req, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        // PING flood: send 15 (default threshold is 10/s).
        for (int i = 0; i < 15; i++) {
          writeFrameHeader(out, 8, 0x6, 0, 0);  // PING, length 8, no flags, stream 0
          out.write(new byte[8]);                // 8 bytes opaque data
        }
        out.flush();
        sock.setSoTimeout(5000);
        int errorCode = readUntilGoaway(sock.getInputStream());
        assertEquals(errorCode, 0xb, "Expected GOAWAY(ENHANCE_YOUR_CALM=0xb), got: " + errorCode);
      }
    }
  }

  @Test
  public void rapid_reset_triggers_goaway() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (req, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        // Rapid Reset (CVE-2023-44487): send HEADERS immediately followed by RST_STREAM, repeating with
        // monotonically increasing stream IDs. This models the real attack pattern where each RST targets
        // a previously-opened stream (not an idle stream). 105 iterations × step 2 = stream IDs 1..209,
        // producing 105 RST_STREAM frames — exceeding the 100/30s threshold.
        // Minimal HPACK block: :method=GET, :path=/, :scheme=http, :authority=localhost
        byte[] minimalHeaders = {
            (byte) 0x82,                                    // :method: GET
            (byte) 0x84,                                    // :path: /
            (byte) 0x86,                                    // :scheme: http
            (byte) 0x41, 0x09,                              // :authority: localhost (literal)
            'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'
        };
        for (int i = 1; i <= 210; i += 2) {
          // HEADERS frame with END_HEADERS | END_STREAM so no body is expected.
          writeFrameHeader(out, minimalHeaders.length, 0x1, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, i);
          out.write(minimalHeaders);
          // RST_STREAM on the same stream ID (Rapid Reset attack pattern).
          writeFrameHeader(out, 4, 0x3, 0, i);
          out.write(new byte[]{0, 0, 0, 0x8}); // CANCEL (0x8)
        }
        out.flush();
        sock.setSoTimeout(5000);
        int errorCode = readUntilGoaway(sock.getInputStream());
        assertEquals(errorCode, 0xb, "Expected GOAWAY(ENHANCE_YOUR_CALM=0xb), got: " + errorCode);
      }
    }
  }

  @Test
  public void settings_flood_triggers_goaway() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (req, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        // SETTINGS flood: 15 within 1s (default threshold is 10/s).
        for (int i = 0; i < 15; i++) {
          writeFrameHeader(out, 0, 0x4, 0, 0);   // SETTINGS, empty payload
        }
        out.flush();
        sock.setSoTimeout(5000);
        int errorCode = readUntilGoaway(sock.getInputStream());
        assertEquals(errorCode, 0xb, "Expected GOAWAY(ENHANCE_YOUR_CALM=0xb), got: " + errorCode);
      }
    }
  }

  @Test
  public void window_update_per_data_frame_download_completes() throws Exception {
    // Use case: A client that returns window credit after every DATA frame it receives, as HAProxy and Go's client do,
    // receives the whole of a large response body.
    int size = 4 * 1024 * 1024;
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      res.setContentLength(size);
      try (var out = res.getOutputStream()) {
        out.write(new byte[size]);
      }
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      var out = sock.getOutputStream();
      var in = sock.getInputStream();
      sock.setSoTimeout(5000);

      // Request the body.
      writeFrame(out, 0x1 /* HEADERS */, 0x5 /* END_STREAM | END_HEADERS */, 1, MINIMAL_HPACK_GET);
      out.flush();

      // Read the body, returning each DATA frame's length to the stream and connection windows as it arrives.
      long received = 0;
      while (true) {
        int[] header = readFrameHeader(in);
        byte[] payload = in.readNBytes(header[3]);
        assertEquals(payload.length, header[3], "EOF while reading a frame payload");
        if (header[0] == 0x7 /* GOAWAY */) {
          fail("GOAWAY with error code [" + goawayErrorCode(payload) + "] after [" + received + "] body bytes");
        }
        if (header[0] != 0x0 /* DATA */) {
          continue;
        }
        received += payload.length;
        if ((header[1] & 0x1 /* END_STREAM */) != 0) {
          break;
        }
        if (payload.length > 0) {
          byte[] increment = ByteBuffer.allocate(4).putInt(payload.length).array();
          writeFrame(out, 0x8 /* WINDOW_UPDATE */, 0, 1, increment);
          writeFrame(out, 0x8 /* WINDOW_UPDATE */, 0, 0, increment);
          out.flush();
        }
      }
      assertEquals(received, size);
    }
  }

  @Test
  public void negative_content_length_yields_rst_stream_protocol_error() throws Exception {
    // Use case: A request whose content-length is negative is reset with PROTOCOL_ERROR, the handler never runs, and
    // the connection keeps serving.
    AtomicBoolean handlerRan = new AtomicBoolean();
    HTTPHandler handler = (req, res) -> {
      handlerRan.set(true);
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      var out = sock.getOutputStream();
      // POST with a negative content-length (literal with indexing, static name index 28).
      byte[] headers = new byte[]{
          (byte) 0x83,
          (byte) 0x84,
          (byte) 0x86,
          (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't',
          (byte) 0x5c, 0x02, '-', '1'
      };
      writeFrameHeader(out, headers.length, 0x1, 0x4 /* END_HEADERS */, 1);
      out.write(headers);
      out.flush();

      sock.setSoTimeout(5000);
      int code = readUntilRstStream(sock.getInputStream());
      assertEquals(code, HTTP2ErrorCode.PROTOCOL_ERROR.value, "Expected RST_STREAM(PROTOCOL_ERROR); got [" + code + "]");
      assertPingAcked(sock);
      assertFalse(handlerRan.get(), "The handler must not run for a request with a negative content-length");
    }
  }

  @DataProvider
  public Object[][] floodGuards() {
    return new Object[][]{
        // Guard, its limit, whether the frames need an open stream, the frame type the server acknowledges each one
        // with (or -1 for none), the frame
        {"empty DATA", limit(rl -> rl.withEmptyDataMax(MAX).withEmptyDataWindowMs(60_000)), true, -1,
            frame((out, i) -> writeFrameHeader(out, 0, 0x0 /* DATA */, 0, 1))},
        {"PING", limit(rl -> rl.withPingMax(MAX).withPingWindowMs(60_000)), false, 0x6,
            frame((out, i) -> {
              writeFrameHeader(out, 8, 0x6 /* PING */, 0, 0);
              out.write(new byte[8]);
            })},
        {"SETTINGS", limit(rl -> rl.withSettingsMax(MAX).withSettingsWindowMs(60_000)), false, 0x4,
            frame((out, i) -> writeFrameHeader(out, 0, 0x4 /* SETTINGS */, 0, 0))},
        {"RST_STREAM", limit(rl -> rl.withRstStreamMax(MAX).withRstStreamWindowMs(60_000)), false, -1,
            frame((out, i) -> {
              // Open a new stream and immediately cancel it.
              int streamId = 1 + 2 * i;
              openStreamWithBodyPending(out, streamId);
              writeFrameHeader(out, 4, 0x3 /* RST_STREAM */, 0, streamId);
              out.write(new byte[]{0, 0, 0, 0x8});
            })},
        {"server RST_STREAM", limit(rl -> rl.withRstStreamMax(MAX).withRstStreamWindowMs(60_000)), false, -1,
            frame((out, i) -> {
              // Open a new stream and immediately make the server reset it.
              int streamId = 1 + 2 * i;
              openStreamWithBodyPending(out, streamId);
              writeSelfDependentPriority(out, streamId);
            })}
    };
  }

  @Test(dataProvider = "floodGuards")
  public void flood_triggers_goaway_at_boundary(String guard, Consumer<HTTP2RateLimits> limit, boolean openStream,
                                                int ackType, FloodFrame frame) throws Exception {
    // Use case: Frames of a rate-limited kind up to the configured maximum are served; one more within the window is a
    // connection ENHANCE_YOUR_CALM.
    try (var server = makeServer("http", bodyWaitingHandler(), sniffListener()).withHTTP2(h2 -> h2.withRateLimits(limit)).start();
         var sock = openH2CConnection(server.getActualPort())) {
      var out = sock.getOutputStream();
      var in = sock.getInputStream();
      sock.setSoTimeout(5000);
      if (openStream) {
        openStreamWithBodyPending(out, 1);
      }

      // Exactly the maximum is served.
      for (int i = 0; i < MAX; i++) {
        frame.write(out, i);
      }
      out.flush();
      if (ackType == -1) {
        assertPingAcked(sock);
      } else {
        for (int i = 0; i < MAX; i++) {
          awaitFrame(in, ackType, 0x1 /* ACK */);
        }
      }

      // One more trips the guard.
      frame.write(out, MAX);
      out.flush();
      assertEquals(readGoaway(in)[1], HTTP2ErrorCode.ENHANCE_YOUR_CALM.value, guard);
    }
  }

  @Test
  public void provoked_resets_do_not_raise_handler_concurrency() throws Exception {
    // Use case: A client that makes the server reset each request it opens can't run more handlers at once than the
    // reset limit allows; the connection is closed with ENHANCE_YOUR_CALM instead.
    // Spec: CVE-2025-8671 (MadeYouReset).
    var running = new AtomicInteger();
    var peak = new AtomicInteger();
    var release = new CountDownLatch(1);
    HTTPHandler handler = (_, res) -> {
      // Work that never touches the request or response, so a reset alone doesn't end it.
      peak.accumulateAndGet(running.incrementAndGet(), Math::max);
      try {
        release.await();
      } catch (InterruptedException ignore) {
      } finally {
        running.decrementAndGet();
      }
      res.setStatus(200);
    };

    var server = makeServer("http", handler, sniffListener())
        .withHTTP2(h2 -> h2.withMaxConcurrentStreams(1).withRateLimits(rl -> rl.withRstStreamMax(MAX).withRstStreamWindowMs(60_000)));
    try (server; var sock = openH2CConnection(server.start().getActualPort())) {
      var out = sock.getOutputStream();
      sock.setSoTimeout(5000);

      // Open far more requests than the reset limit, provoking a reset of each one.
      int attempts = MAX * 4;
      try {
        for (int i = 0; i < attempts; i++) {
          int streamId = 1 + 2 * i;
          writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, streamId);
          out.write(MINIMAL_HPACK_GET);
          writeSelfDependentPriority(out, streamId);
        }
        out.flush();
      } catch (IOException ignore) {
        // The server may close the connection while the rest of the flood is still being written.
      }

      // The connection is closed once the limit is crossed, and no more handlers were started than that.
      assertEquals(readGoaway(sock.getInputStream())[1], HTTP2ErrorCode.ENHANCE_YOUR_CALM.value);
      assertTrue(peak.get() <= MAX + 1, "[" + peak.get() + "] handlers ran at once");
    } finally {
      release.countDown();
    }
  }

  @Test
  public void stream_errors_without_a_handler_do_not_count_as_resets() throws Exception {
    // Use case: A stream error on a stream that no handler is running for is answered with RST_STREAM and never counts
    // toward the reset limit, so the connection keeps serving.
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, sniffListener())
        .withHTTP2(h2 -> h2.withRateLimits(rl -> rl.withRstStreamMax(MAX).withRstStreamWindowMs(60_000))).start();
         var sock = openH2CConnection(server.getActualPort())) {
      var out = sock.getOutputStream();
      sock.setSoTimeout(5000);

      // More stream errors than the reset limit, each on a stream that was never opened.
      for (int i = 0; i < MAX * 2; i++) {
        writeSelfDependentPriority(out, 1 + 2 * i);
      }
      out.flush();

      assertPingAcked(sock);
    }
  }

  /** Handler that waits for a request body; streams opened without END_STREAM stay open. */
  private static HTTPHandler bodyWaitingHandler() {
    return (req, res) -> {
      req.getInputStream().readAllBytes();
      res.setStatus(200);
    };
  }

  /** Writes HEADERS for a GET on {@code streamId} with END_HEADERS but no END_STREAM. */
  private void openStreamWithBodyPending(OutputStream out, int streamId) throws Exception {
    writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1, 0x4 /* END_HEADERS */, streamId);
    out.write(MINIMAL_HPACK_GET);
  }

  /** Writes a PRIORITY frame that makes {@code streamId} depend on itself, a stream error (RFC 9113 §5.3.1). */
  private void writeSelfDependentPriority(OutputStream out, int streamId) throws Exception {
    writeFrameHeader(out, 5, 0x2 /* PRIORITY */, 0, streamId);
    out.write(ByteBuffer.allocate(5).putInt(streamId).put((byte) 0).array());
  }

  /** Names a lambda as a {@link FloodFrame} so it can sit in a data provider row. */
  private static FloodFrame frame(FloodFrame frame) {
    return frame;
  }

  /** Names a lambda as a rate-limit configurer so it can sit in a data provider row. */
  private static Consumer<HTTP2RateLimits> limit(Consumer<HTTP2RateLimits> limit) {
    return limit;
  }

  /** Writes the frame for position {@code index} in a flood. */
  @FunctionalInterface
  private interface FloodFrame {
    void write(OutputStream out, int index) throws Exception;
  }
}
