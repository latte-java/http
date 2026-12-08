/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import static org.testng.Assert.*;

/**
 * Probes for unverified HTTP/2 observations. Each test asserts the behavior RFC 9113 calls for, so a failing test
 * demonstrates a defect. This class lives on a scratch branch as evidence and is not meant to be merged as is.
 */
public class HTTP2ObservationsProbeTest extends BaseHTTP2RawTest {
  private static final int PROTOCOL_ERROR = 0x1;

  private static final int REFUSED_STREAM = 0x7;

  @DataProvider
  public Object[][] endings() {
    return new Object[][]{
        {false},
        {true}
    };
  }

  @DataProvider
  public Object[][] lateFrames() {
    return new Object[][]{
        {"DATA"},
        {"WINDOW_UPDATE"},
        {"TRAILERS"}
    };
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Observation 2: a stream refused at the MAX_CONCURRENT_STREAMS cap
  // ---------------------------------------------------------------------------------------------------------------

  @Test(dataProvider = "endings")
  public void obs2_restOfStreamRefusedAtConcurrencyCapIsIgnored(boolean trailers) throws Exception {
    // Use case: A request refused at the concurrency cap may already have its body and trailers in flight. Those
    // frames are ignored, the connection stays up, and the streams that hold the cap still get their responses.
    var started = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      started.countDown();
      release.await();
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler, sniffListener()).withHTTP2(h2 -> h2.withMaxConcurrentStreams(2)).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // Fill the cap with two blocked handlers.
      writeHeaders(out, 1, true, MINIMAL_HPACK_GET);
      writeHeaders(out, 3, true, MINIMAL_HPACK_GET);
      assertTrue(started.await(5, TimeUnit.SECONDS));

      // One more stream, with a body to come, is refused.
      writeHeaders(out, 5, false, post());
      assertEquals(rstCode(awaitFrame(in, 0x3, 0)), REFUSED_STREAM);

      // The rest of the refused request arrives anyway.
      writeData(out, 5, new byte[10], !trailers);
      if (trailers) {
        writeHeaders(out, 5, true, literal("x-trailer", "v"));
      }

      // The connection is still served.
      assertPingAcked(socket);

      // Both in-flight streams complete.
      release.countDown();
      var responded = new HashSet<Integer>();
      while (responded.size() < 2) {
        int[] header = readFrameHeader(in);
        in.readNBytes(header[3]);
        assertNotEquals(header[0], 0x7, "Unexpected GOAWAY");
        if (header[0] == 0x1) {
          responded.add(header[2]);
        }
      }
      assertEquals(responded, Set.of(1, 3));
    } finally {
      release.countDown();
    }
  }

  @Test
  public void obs2_goawayLastStreamIdExcludesStreamRefusedAtConcurrencyCap() throws Exception {
    // Use case: A stream refused at the concurrency cap was never processed, so a later GOAWAY names the highest stream
    // that was accepted as its last stream. RFC 9113 section 6.8 allows a higher value, so a failure here is a
    // precision loss and not a protocol violation.
    var started = new CountDownLatch(2);
    var release = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      started.countDown();
      release.await();
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler, sniffListener()).withHTTP2(h2 -> h2.withMaxConcurrentStreams(2)).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // Fill the cap, then have one more stream refused.
      writeHeaders(out, 1, true, MINIMAL_HPACK_GET);
      writeHeaders(out, 3, true, MINIMAL_HPACK_GET);
      assertTrue(started.await(5, TimeUnit.SECONDS));
      writeHeaders(out, 5, true, MINIMAL_HPACK_GET);
      assertEquals(rstCode(awaitFrame(in, 0x3, 0)), REFUSED_STREAM);

      // Force a GOAWAY with a connection error: a zero increment on the connection window.
      writeFrameHeader(out, 4, 0x8 /* WINDOW_UPDATE */, 0, 0);
      out.write(new byte[4]);
      out.flush();

      int[] goaway = readGoaway(in);
      assertEquals(goaway[1], PROTOCOL_ERROR);
      assertEquals(goaway[0], 3, "GOAWAY last-stream-id");
    } finally {
      release.countDown();
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Observation 3: frames in flight on a stream the server reset
  // ---------------------------------------------------------------------------------------------------------------

  @Test(dataProvider = "lateFrames")
  public void obs3_framesInFlightAfterServerResetAreIgnored(String lateFrame) throws Exception {
    // Use case: After the server resets a live stream, a frame the client had already sent on it is ignored. The
    // connection stays up and a later stream is served, including one that relies on a header the late trailers
    // added to the HPACK dynamic table.
    var calls = new AtomicInteger();
    var probeHeader = new CompletableFuture<String>();
    HTTPHandler handler = (req, res) -> {
      if (calls.incrementAndGet() == 1) {
        req.getInputStream().readAllBytes();
      } else {
        probeHeader.complete(String.valueOf(req.getHeader("x-probe")));
      }
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // Send more body than declared so the server resets the stream.
      writeHeaders(out, 1, false, post(literal("content-length", "5")));
      writeData(out, 1, new byte[10], false);
      assertEquals(rstCode(awaitFrame(in, 0x3, 0)), PROTOCOL_ERROR);

      // A frame the client sent before it saw the reset.
      boolean trailers = lateFrame.equals("TRAILERS");
      switch (lateFrame) {
        case "DATA" -> writeData(out, 1, new byte[10], true);
        case "WINDOW_UPDATE" -> {
          writeFrameHeader(out, 4, 0x8 /* WINDOW_UPDATE */, 0, 1);
          out.write(new byte[]{0, 0, 0, 1});
          out.flush();
        }
        // Trailers that add an entry to the HPACK dynamic table.
        default -> writeHeaders(out, 1, true, indexedLiteral("x-probe", "v"));
      }

      // The connection is still served.
      assertPingAcked(socket);

      // A later stream works. After trailers it refers to the dynamic table entry they added.
      byte[] get = trailers
          ? concat(new byte[]{(byte) 0x82, (byte) 0x84, (byte) 0x86, 0x01, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't', (byte) 0xBE})
          : MINIMAL_HPACK_GET;
      writeHeaders(out, 3, true, get);
      assertEquals(firstHeadersOrReset(in, 3)[0], 0x1, "Expected a response on the later stream");
      if (trailers) {
        assertEquals(probeHeader.get(5, TimeUnit.SECONDS), "v");
      }
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Observation 4: a body shorter than content-length
  // ---------------------------------------------------------------------------------------------------------------

  @Test(dataProvider = "endings")
  public void obs4_shortBodyIsMalformed(boolean trailers) throws Exception {
    // Use case: A request that ends with fewer body bytes than its content-length declares is malformed, whether the
    // stream ends on a DATA frame or on trailers. The stream is reset and the handler never sees a complete body.
    var outcome = new CompletableFuture<>();
    HTTPHandler handler = (req, res) -> {
      try {
        outcome.complete(req.getInputStream().readAllBytes().length);
      } catch (Throwable t) {
        outcome.complete(t);
        throw t;
      }
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // Declare a length, send less, and end the stream.
      writeHeaders(out, 1, false, post(literal("content-length", "10")));
      writeData(out, 1, new byte[5], false);
      if (trailers) {
        writeHeaders(out, 1, true, literal("x-trailer", "v"));
      } else {
        writeData(out, 1, new byte[0], true);
      }

      int[] first = firstHeadersOrReset(in, 1);
      assertEquals(first[0], 0x3, "Expected RST_STREAM but got a response; the handler saw [" + outcome.getNow("nothing yet") + "]");
      assertEquals(first[1], PROTOCOL_ERROR);
      assertTrue(outcome.get(5, TimeUnit.SECONDS) instanceof EOFException, String.valueOf(outcome.get()));
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Observation 5: bodies without a content-length
  // ---------------------------------------------------------------------------------------------------------------

  @Test(dataProvider = "endings")
  public void obs5_gzipBodyIsDecoded(boolean contentLength) throws Exception {
    // Use case: A gzip request body reaches the handler decompressed, with or without a content-length header.
    String text = "Hello HTTP/2 world. ".repeat(20);
    var compressed = new ByteArrayOutputStream();
    try (var gzip = new GZIPOutputStream(compressed)) {
      gzip.write(text.getBytes(StandardCharsets.UTF_8));
    }
    byte[] body = compressed.toByteArray();

    var outcome = bodyProbe(body, contentLength
        ? post(literal("content-encoding", "gzip"), literal("content-length", String.valueOf(body.length)))
        : post(literal("content-encoding", "gzip")), req -> new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8), null);
    assertEquals(outcome, text);
  }

  @Test
  public void obs5_plainBodyWithoutContentLengthIsDelivered() throws Exception {
    // Use case: An uncompressed request body sent without a content-length header reaches the handler intact.
    String text = "plain body";
    var outcome = bodyProbe(text.getBytes(StandardCharsets.UTF_8), post(),
        req -> new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8), null);
    assertEquals(outcome, text);
  }

  @Test
  public void obs5_formBodyWithoutContentLengthIsParsed() throws Exception {
    // Use case: A form body sent without a content-length header is parsed into form data.
    var outcome = bodyProbe("name=value&other=thing".getBytes(StandardCharsets.UTF_8),
        post(literal("content-type", "application/x-www-form-urlencoded")),
        req -> String.valueOf(req.getFormData().get("name")), null);
    assertEquals(outcome, "[value]");
  }

  @Test
  public void obs5_multipartBodyWithoutContentLengthIsParsed() throws Exception {
    // Use case: A multipart body sent without a content-length header is parsed into form data.
    String body = "--bound\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\nvalue\r\n--bound--\r\n";
    var outcome = bodyProbe(body.getBytes(StandardCharsets.UTF_8),
        post(literal("content-type", "multipart/form-data; boundary=bound")),
        req -> String.valueOf(req.getFormData().get("name")), null);
    assertEquals(outcome, "[value]");
  }

  @Test
  public void obs5_maxBodySizeAppliesWithoutContentLength() throws Exception {
    // Use case: A body sent without a content-length header that exceeds the configured maximum fails the handler's
    // read with a content-too-large error.
    var outcome = bodyProbe(new byte[100], post(), req -> req.getInputStream().readAllBytes().length, Map.of("*", 10L));
    assertTrue(outcome instanceof ContentTooLargeException, String.valueOf(outcome));
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Observation 6: the end-of-body sentinel and a full pipe
  // ---------------------------------------------------------------------------------------------------------------

  @Test(dataProvider = "endings")
  public void obs6_endOfBodyOnFullPipeDoesNotStallConnection(boolean trailers) throws Exception {
    // Use case: The end of a request body arriving while the handler has left a full pipe of body data unread does not
    // hold up the connection. Other frames are answered and another stream is served.
    var calls = new AtomicInteger();
    var release = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      if (calls.incrementAndGet() == 1) {
        release.await();
        req.getInputStream().readAllBytes();
      }
      res.setStatus(200);
    };

    // The slow-read reaper is off so that it can't end the stalled connection before the PING times out, and the
    // handler read timeout is far below the PING wait to show it does not bound the stall.
    try (var server = makeServer("http", handler, sniffListener()).withMinimumReadThroughput(-1)
                                                                  .withHTTP2(h2 -> h2.withHandlerReadTimeout(java.time.Duration.ofMillis(500)))
                                                                  .start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(3_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // Fill the stream's body pipe with the smallest frames, well inside the flow-control window, then end the body.
      writeHeaders(out, 1, false, post());
      for (int i = 0; i < 16; i++) {
        writeData(out, 1, new byte[1], false);
      }
      if (trailers) {
        writeHeaders(out, 1, true, literal("x-trailer", "v"));
      } else {
        writeData(out, 1, new byte[0], true);
      }

      // The reader thread still answers a PING.
      try {
        assertPingAcked(socket);
      } catch (SocketTimeoutException e) {
        // Show the stall was the unread pipe: once the handler reads, the pending PING is answered.
        release.countDown();
        awaitFrame(in, 0x6, 0x1);
        fail("The reader thread stalled on the end-of-body sentinel: no PING ACK until the handler read the body");
      }

      // Another stream is served while the first handler still has not read.
      writeHeaders(out, 3, true, MINIMAL_HPACK_GET);
      assertEquals(firstHeadersOrReset(in, 3)[0], 0x1);
    } finally {
      release.countDown();
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Helpers
  // ---------------------------------------------------------------------------------------------------------------

  /**
   * Sends a POST with the given header block and body on a new connection, ending the stream on the DATA frame.
   * Returns what {@code read} returned in the handler, or the exception it threw.
   */
  private Object bodyProbe(byte[] body, byte[] headerBlock, BodyReader read, Map<String, Long> maxRequestBodySize) throws Exception {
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
    try (var started = server.start(); var socket = openH2CConnection(started.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      writeHeaders(out, 1, false, headerBlock);
      writeData(out, 1, body, true);
      return outcome.get(5, TimeUnit.SECONDS);
    }
  }

  // ---------------------------------------------------------------------------------------------------------------
  // Observation 7: a complete response sent while the request is still open
  // ---------------------------------------------------------------------------------------------------------------

  @DataProvider
  public Object[][] earlyResponses() {
    return new Object[][]{
        {"IGNORE", true},
        {"IGNORE", false},
        {"PARTIAL", true},
        {"PARTIAL", false},
        {"EXCEPTION", true},
        {"EXCEPTION", false}
    };
  }

  @DataProvider
  public Object[][] earlyResponseModes() {
    return new Object[][]{
        {"IGNORE"},
        {"PARTIAL"},
        {"EXCEPTION"}
    };
  }

  @Test(dataProvider = "earlyResponses")
  public void obs7_restOfRequestAfterEarlyResponseIsAccepted(String mode, boolean trailers) throws Exception {
    // Use case: A handler answers before the client has finished the request, and the client then sends the rest of
    // the body and ends the request. The connection stays up, a stream in flight completes, and trailers are decoded.
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var handlerThread = new CompletableFuture<Thread>();
    var probeHeader = new CompletableFuture<String>();
    HTTPHandler handler = earlyResponseHandler(mode, started, release, handlerThread, probeHeader);

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();
      var trace = new ArrayList<String>();

      // Put one stream in flight with its handler blocked.
      writeHeaders(out, 1, true, MINIMAL_HPACK_GET);
      assertTrue(started.await(5, TimeUnit.SECONDS));

      // Open a request with a body to come, and read the complete response to it.
      openRequestAndReadEarlyResponse(mode, out, in, 3, handlerThread, trace);
      trace.addAll(framesUntilPingAck(socket));
      System.out.println("obs7 frames after early response [" + mode + "]: " + trace);
      if (mode.equals("EXCEPTION")) {
        assertTrue(trace.contains("RST_STREAM(stream=3, code=0)"), "Frames were " + trace);
      }

      // The client continues the body.
      writeData(out, 3, new byte[10], false);
      assertTrue(framesUntilPingAck(socket).stream().noneMatch(f -> f.startsWith("GOAWAY")));

      // The client ends the request. Trailers add an entry to the HPACK dynamic table.
      if (trailers) {
        writeHeaders(out, 3, true, indexedLiteral("x-probe", "v"));
      } else {
        writeData(out, 3, new byte[10], true);
      }

      // The connection is still served.
      var afterEnd = framesUntilPingAck(socket);
      assertTrue(afterEnd.stream().noneMatch(f -> f.startsWith("GOAWAY")), "Frames after the request ended were " + afterEnd);

      // The stream in flight completes.
      release.countDown();
      assertEquals(firstHeadersOrReset(in, 1)[0], 0x1);

      // A new stream is served. After trailers it refers to the dynamic table entry they added.
      byte[] get = trailers ? concat(MINIMAL_HPACK_GET, new byte[]{(byte) 0xBF}) : MINIMAL_HPACK_GET;
      writeHeaders(out, 5, true, get);
      assertEquals(firstHeadersOrReset(in, 5)[0], 0x1);
      if (trailers) {
        assertEquals(probeHeader.get(5, TimeUnit.SECONDS), "v");
      }
    } finally {
      release.countDown();
    }
  }

  @Test(dataProvider = "earlyResponseModes")
  public void obs7_connectionCreditReturnsForBodyAfterEarlyResponse(String mode) throws Exception {
    // Use case: Body data the client sends after an early response still counts against the connection window, so the
    // server returns that credit with a connection WINDOW_UPDATE.
    var frames = bodyAfterEarlyResponse(mode);
    assertTrue(frames.stream().anyMatch(f -> f.startsWith("WINDOW_UPDATE(stream=0,")), "Frames were " + frames);
  }

  @Test(dataProvider = "earlyResponseModes")
  public void obs7_streamCreditOrResetFollowsBodyAfterEarlyResponse(String mode) throws Exception {
    // Use case: A client that keeps uploading after an early response is either told to stop with a reset or given
    // stream credit, so the rest of its request is never stuck waiting on a window nobody will open.
    var frames = bodyAfterEarlyResponse(mode);
    assertTrue(frames.stream().anyMatch(f -> f.startsWith("WINDOW_UPDATE(stream=3,") || f.startsWith("RST_STREAM(stream=3,")),
        "Frames were " + frames);
  }

  /**
   * Has a handler respond early on a stream, then sends most of a stream window of body on it. Returns every frame the
   * server sent from the response on, up to the answer to a PING sent after the body.
   */
  private List<String> bodyAfterEarlyResponse(String mode) throws Exception {
    var handlerThread = new CompletableFuture<Thread>();
    HTTPHandler handler = earlyResponseHandler(mode, new CountDownLatch(1), new CountDownLatch(0), handlerThread, new CompletableFuture<>());

    try (var server = makeServer("http", handler, sniffListener()).withHTTP2(h2 -> h2.withConnectionWindowSize(65_535)).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();
      var trace = new ArrayList<String>();

      openRequestAndReadEarlyResponse(mode, out, in, 3, handlerThread, trace);

      // More than half of both the connection window and the stream window.
      for (int i = 0; i < 3; i++) {
        writeData(out, 3, new byte[16_384], false);
      }
      trace.addAll(framesUntilPingAck(socket));
      assertTrue(trace.stream().noneMatch(f -> f.startsWith("GOAWAY")), "Frames were " + trace);
      return trace;
    }
  }

  /**
   * A handler that blocks a GET until released, reports the probe header of a request that has one, and answers a POST
   * early: without reading the body, after reading part of it, or by throwing a processing exception.
   */
  private static HTTPHandler earlyResponseHandler(String mode, CountDownLatch started, CountDownLatch release,
                                                  CompletableFuture<Thread> handlerThread, CompletableFuture<String> probeHeader) {
    return (req, res) -> {
      if (req.getHeader("x-probe") != null) {
        probeHeader.complete(req.getHeader("x-probe"));
      } else if (req.getMethod().is(HTTPMethod.POST)) {
        handlerThread.complete(Thread.currentThread());
        if (mode.equals("EXCEPTION")) {
          throw new HTTPProcessingException(401, "Unauthorized") {
          };
        }
        if (mode.equals("PARTIAL")) {
          assertEquals(req.getInputStream().readNBytes(10).length, 10);
        }
        res.setStatus(200);
        res.getOutputStream().write("early".getBytes(StandardCharsets.UTF_8));
        return;
      } else {
        started.countDown();
        release.await();
      }
      res.setStatus(200);
    };
  }

  /**
   * Sends PING and returns a description of every frame the server sent before it answered, a GOAWAY included.
   */
  private List<String> framesUntilPingAck(Socket socket) throws Exception {
    var out = socket.getOutputStream();
    var in = socket.getInputStream();
    writeFrameHeader(out, 8, 0x6 /* PING */, 0, 0);
    out.write(new byte[8]);
    out.flush();

    var frames = new ArrayList<String>();
    while (true) {
      int[] header = readFrameHeader(in);
      byte[] payload = in.readNBytes(header[3]);
      if (header[0] == 0x6 && (header[1] & 0x1) != 0) {
        return frames;
      }
      frames.add(describe(header, payload));
      if (header[0] == 0x7) {
        return frames;
      }
    }
  }

  private static String describe(int[] header, byte[] payload) {
    return switch (header[0]) {
      case 0x0 -> "DATA(stream=" + header[2] + ", length=" + header[3] + ", endStream=" + ((header[1] & 0x1) != 0) + ")";
      case 0x1 -> "HEADERS(stream=" + header[2] + ", endStream=" + ((header[1] & 0x1) != 0) + ")";
      case 0x3 -> "RST_STREAM(stream=" + header[2] + ", code=" + rstCode(payload) + ")";
      case 0x7 -> "GOAWAY(lastStream=" + ByteBuffer.wrap(payload).getInt() + ", code=" + goawayErrorCode(payload) + ")";
      case 0x8 -> "WINDOW_UPDATE(stream=" + header[2] + ", increment=" + ByteBuffer.wrap(payload).getInt() + ")";
      default -> "FRAME(type=" + header[0] + ", stream=" + header[2] + ")";
    };
  }

  /**
   * Opens a POST on {@code streamId} without ending it, reads the response to its END_STREAM, and waits for the handler
   * thread to finish so that the server's cleanup of the stream has run. Adds each frame read to {@code trace}.
   */
  private void openRequestAndReadEarlyResponse(String mode, OutputStream out, InputStream in, int streamId,
                                               CompletableFuture<Thread> handlerThread, List<String> trace) throws Exception {
    writeHeaders(out, streamId, false, post());
    if (mode.equals("PARTIAL")) {
      writeData(out, streamId, new byte[10], false);
    }

    while (true) {
      int[] header = readFrameHeader(in);
      byte[] payload = in.readNBytes(header[3]);
      trace.add(describe(header, payload));
      assertNotEquals(header[0], 0x7, "Unexpected GOAWAY, frames were " + trace);
      if (header[2] == streamId && (header[0] == 0x0 || header[0] == 0x1) && (header[1] & 0x1) != 0) {
        break;
      }
    }

    Thread thread = handlerThread.get(5, TimeUnit.SECONDS);
    thread.join(5_000);
    assertFalse(thread.isAlive(), "The handler thread did not finish");
  }

  private static byte[] concat(byte[]... parts) {
    var out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.writeBytes(part);
    }
    return out.toByteArray();
  }

  /**
   * Reads frames until a HEADERS or RST_STREAM frame arrives on {@code streamId}. Returns {type, RST error code or 0}.
   * Fails on GOAWAY.
   */
  private int[] firstHeadersOrReset(InputStream in, int streamId) throws Exception {
    while (true) {
      int[] header = readFrameHeader(in);
      byte[] payload = in.readNBytes(header[3]);
      if (header[0] == 0x7) {
        fail("Unexpected GOAWAY with error code [" + goawayErrorCode(payload) + "]");
      }
      if (header[2] == streamId && header[0] == 0x1) {
        return new int[]{0x1, 0};
      }
      if (header[2] == streamId && header[0] == 0x3) {
        return new int[]{0x3, rstCode(payload)};
      }
    }
  }

  /** HPACK literal header field with incremental indexing and a new name. */
  private static byte[] indexedLiteral(String name, String value) {
    return concat(new byte[]{0x40, (byte) name.length()}, name.getBytes(StandardCharsets.US_ASCII),
        new byte[]{(byte) value.length()}, value.getBytes(StandardCharsets.US_ASCII));
  }

  /** HPACK literal header field without indexing and with a new name. */
  private static byte[] literal(String name, String value) {
    return concat(new byte[]{0x00, (byte) name.length()}, name.getBytes(StandardCharsets.US_ASCII),
        new byte[]{(byte) value.length()}, value.getBytes(StandardCharsets.US_ASCII));
  }

  /** A POST header block that adds nothing to the HPACK dynamic table, followed by {@code extra} fields. */
  private static byte[] post(byte[]... extra) {
    byte[] base = {(byte) 0x83, (byte) 0x84, (byte) 0x86, 0x01, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'};
    return concat(base, concat(extra));
  }

  private static int rstCode(byte[] payload) {
    return ByteBuffer.wrap(payload).getInt();
  }

  private void writeData(OutputStream out, int streamId, byte[] data, boolean endStream) throws Exception {
    writeFrameHeader(out, data.length, 0x0 /* DATA */, endStream ? 0x1 /* END_STREAM */ : 0, streamId);
    out.write(data);
    out.flush();
  }

  private void writeHeaders(OutputStream out, int streamId, boolean endStream, byte[] block) throws Exception {
    writeFrameHeader(out, block.length, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */ | (endStream ? 0x1 : 0), streamId);
    out.write(block);
    out.flush();
  }

  @FunctionalInterface
  private interface BodyReader {
    Object read(HTTPRequest request) throws Exception;
  }
}
