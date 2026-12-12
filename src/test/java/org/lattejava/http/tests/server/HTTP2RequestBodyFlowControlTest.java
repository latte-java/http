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
 */
public class HTTP2RequestBodyFlowControlTest extends BaseHTTP2RawTest {
  private static final int FLOW_CONTROL_ERROR = 0x3;
  // Long enough to tell a reader that waits on a handler from one that answers at once, and shorter than the delay
  // before the server measures write throughput, so a stream held in flight is not evicted as a slow writer first.
  private static final Duration HANDLER_READ_TIMEOUT = Duration.ofMillis(800);
  private static final int NO_ERROR = 0x0;
  private static final long PROMPT_MILLIS = HANDLER_READ_TIMEOUT.toMillis() / 2;
  // The stream receive window the server advertises by default.
  private static final int STREAM_WINDOW = 65_535;

  @DataProvider
  public Object[][] earlyEndings() {
    // Whether the handler fails instead of answering, and the first byte of the response header block.
    return new Object[][]{
        {false, (byte) 0x88 /* :status 200 */},
        {true, (byte) 0x8C /* :status 400 */}
    };
  }

  @Test(dataProvider = "earlyEndings")
  public void early_response_with_unread_body_resets_stream_once(boolean handlerFails, byte status) throws Exception {
    // Use case: A handler ends its stream without reading a body that fills the stream window, by answering or by
    // failing with a processing error. The client gets the response and one RST_STREAM(NO_ERROR), and the connection
    // answers a PING at once and completes the stream in flight.
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var respond = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      if (req.getMethod().is(HTTPMethod.POST)) {
        respond.await();
        if (handlerFails) {
          throw new BadRequestException("Expected by the test");
        }
      } else {
        started.countDown();
        release.await();
      }
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener())
        .withHTTP2(h2 -> h2.withHandlerReadTimeout(HANDLER_READ_TIMEOUT)).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Put one stream in flight with its handler blocked.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1, MINIMAL_HPACK_GET);
      out.flush();
      assertTrue(started.await(30, TimeUnit.SECONDS));

      // Fill the window of a second stream whose handler is not reading, and give the server time to take the frames.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 3, post());
      writeBody(out, 3, STREAM_WINDOW, 1024);
      out.flush();
      Thread.sleep(200);

      // The handler ends the stream: the response arrives, then the reset that stops the upload.
      respond.countDown();
      Frame response = awaitFrameOn(in, 3, 0x1 /* HEADERS */);
      assertEquals(response.payload()[0], status);
      Frame reset = awaitFrameOn(in, 3, 0x3 /* RST_STREAM */);
      assertEquals(errorCode(reset), NO_ERROR);

      // The reader is not held by the body nobody read, and no second reset follows the first.
      long start = System.nanoTime();
      List<Frame> beforeAck = framesUntilPingAck(sock);
      long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      assertNoFramesOn(beforeAck, 3);
      assertTrue(elapsedMillis < PROMPT_MILLIS, "The PING was answered after [" + elapsedMillis + "] ms");

      // The stream in flight completes.
      release.countDown();
      assertEquals(awaitFrameOn(in, 1, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
    } finally {
      respond.countDown();
      release.countDown();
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
    try (var server = makeServer("http", handler, sniffListener())
        .withHTTP2(h2 -> h2.withHandlerReadTimeout(HANDLER_READ_TIMEOUT)).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Use up the stream window.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());
      writeBody(out, 1, STREAM_WINDOW, 1024);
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
  public void upload_larger_than_stream_window_completes_with_slow_handler() throws Exception {
    // Use case: A client that sends only what the stream window allows uploads a body several windows long to a handler
    // that pauses between reads for longer than the handler read timeout. The handler gets every byte in order and
    // the stream is never reset.
    Duration handlerReadTimeout = Duration.ofMillis(200);
    byte[] body = new byte[3 * STREAM_WINDOW];
    for (int i = 0; i < body.length; i++) {
      body[i] = (byte) (i % 251);
    }

    var received = new CompletableFuture<byte[]>();
    HTTPHandler handler = (req, res) -> {
      var bytes = new ByteArrayOutputStream();
      InputStream in = req.getInputStream();
      while (true) {
        Thread.sleep(handlerReadTimeout.toMillis() * 3 / 2);
        byte[] part = in.readNBytes(STREAM_WINDOW);
        if (part.length == 0) {
          break;
        }
        bytes.write(part);
      }
      received.complete(bytes.toByteArray());
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener())
        .withHTTP2(h2 -> h2.withHandlerReadTimeout(handlerReadTimeout)).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();
      writeFrame(out, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1, post());

      // Send the body in small frames, waiting for a WINDOW_UPDATE whenever the stream window is used up. The body is
      // smaller than the connection window, so only the stream window can hold the client back.
      int credit = STREAM_WINDOW;
      int sent = 0;
      while (sent < body.length) {
        while (credit == 0) {
          out.flush();
          Frame frame = readFrame(in);
          assertNotGoaway(frame);
          if (frame.streamId() == 1) {
            String payload = Arrays.toString(frame.payload());
            assertEquals(frame.type(), 0x8 /* WINDOW_UPDATE */, "Unexpected frame with payload " + payload);
            credit += ByteBuffer.wrap(frame.payload()).getInt();
          }
        }

        int length = Math.min(Math.min(credit, 1024), body.length - sent);
        byte[] data = Arrays.copyOfRange(body, sent, sent + length);
        writeFrame(out, 0x0 /* DATA */, sent + length == body.length ? 0x1 /* END_STREAM */ : 0, 1, data);
        sent += length;
        credit -= length;
      }
      out.flush();

      // The handler read the whole body and answered.
      assertEquals(received.get(30, TimeUnit.SECONDS), body);
      assertEquals(awaitFrameOn(in, 1, 0x1 /* HEADERS */).payload()[0], (byte) 0x88 /* :status 200 */);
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

  private Frame readFrame(InputStream in) throws Exception {
    int[] header = readFrameHeader(in);
    byte[] payload = in.readNBytes(header[3]);
    assertEquals(payload.length, header[3], "EOF while reading a frame payload");
    return new Frame(header[0], header[1], header[2], payload);
  }

  /** Writes {@code length} bytes of body on {@code streamId} as DATA frames of at most {@code frameSize} bytes. */
  private void writeBody(OutputStream out, int streamId, int length, int frameSize) throws Exception {
    for (int sent = 0; sent < length; sent += frameSize) {
      writeFrame(out, 0x0 /* DATA */, 0, streamId, new byte[Math.min(frameSize, length - sent)]);
    }
  }

  /** Writes one whole frame: its header and payload. */
  private void writeFrame(OutputStream out, int type, int flags, int streamId, byte[] payload) throws Exception {
    writeFrameHeader(out, payload.length, type, flags, streamId);
    out.write(payload);
  }

  private record Frame(int type, int flags, int streamId, byte[] payload) {
  }
}
