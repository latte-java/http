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
 * A request body on an HTTP/2 stream that is reset before END_STREAM. The handler's read must fail the way a truncated
 * HTTP/1.1 body does, so a partial upload is never mistaken for a complete one.
 */
public class HTTP2RequestBodyResetTest extends BaseHTTP2RawTest {
  private static final int CANCEL = 0x8;

  private static final int PROTOCOL_ERROR = 0x1;

  @DataProvider
  public Object[][] contentLengths() {
    return new Object[][]{
        {false},
        {true}
    };
  }

  @Test(dataProvider = "contentLengths")
  public void clientResetFailsBodyRead(boolean contentLength) throws Exception {
    // Use case: A handler reading a request body when the client resets the stream gets an EOFException instead of a
    // clean end of body. The server sends nothing more on that stream and keeps serving the connection.
    var reading = new CountDownLatch(1);
    var outcome = new CompletableFuture<>();
    HTTPHandler handler = bodyRecordingHandler(reading, null, outcome);

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // Send part of a body and wait until the server has passed it to the handler.
      writePost(out, 1, contentLength ? 100 : -1);
      assertTrue(reading.await(5, TimeUnit.SECONDS));
      writeData(out, 1, 50, false);
      assertPingAcked(socket);

      // Reset the stream instead of finishing the body.
      writeRstStream(out, 1, CANCEL);
      assertTrue(outcome.get(5, TimeUnit.SECONDS) instanceof EOFException, String.valueOf(outcome.get()));

      // The next stream is served, and the reset stream gets no response and no RST_STREAM in the meantime.
      assertNextStreamServedWithoutFramesOn(socket, 1);
    }
  }

  @Test
  public void clientResetBeforeHandlerReads() throws Exception {
    // Use case: A handler that starts reading the body after the client reset the stream gets an EOFException, not the
    // bytes that arrived before the reset followed by a clean end of body.
    var release = new CountDownLatch(1);
    var outcome = new CompletableFuture<>();
    HTTPHandler handler = bodyRecordingHandler(null, release, outcome);

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();

      // Send part of a body, reset the stream, and wait until the server has processed the reset.
      writePost(out, 1, -1);
      writeData(out, 1, 50, false);
      writeRstStream(out, 1, CANCEL);
      assertPingAcked(socket);

      // Only now does the handler read.
      release.countDown();
      assertTrue(outcome.get(5, TimeUnit.SECONDS) instanceof EOFException, String.valueOf(outcome.get()));
    } finally {
      release.countDown();
    }
  }

  @Test
  public void clientResetWithUnreadBodyDoesNotStallConnection() throws Exception {
    // Use case: A reset arriving while the handler has left a whole stream window of body data unread is processed at
    // once, so the connection keeps answering other frames.
    var release = new CountDownLatch(1);
    var outcome = new CompletableFuture<>();
    HTTPHandler handler = bodyRecordingHandler(null, release, outcome);

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();

      // Spend the whole stream window, then reset the stream.
      writePost(out, 1, -1);
      for (int i = 0; i < 3; i++) {
        writeData(out, 1, 16_384, false);
      }
      writeData(out, 1, 16_383, false);
      writeRstStream(out, 1, CANCEL);

      // The reader thread is not stuck behind the unread body.
      assertPingAcked(socket);

      release.countDown();
      assertTrue(outcome.get(5, TimeUnit.SECONDS) instanceof EOFException, String.valueOf(outcome.get()));
    } finally {
      release.countDown();
    }
  }

  @Test
  public void readAfterEarlyResponseFails() throws Exception {
    // Use case: A handler answers before the request body has ended and leaves the body to another thread. The server
    // resets the stream, so that thread's read fails with an EOFException instead of waiting for data the server now
    // ignores.
    var outcome = new CompletableFuture<>();
    HTTPHandler handler = (req, res) -> {
      InputStream body = req.getInputStream();
      Thread.ofVirtual().start(() -> {
        try {
          outcome.complete(body.readAllBytes().length);
        } catch (Throwable t) {
          outcome.complete(t);
        }
      });
      res.setStatus(200);
    };

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();

      // Send part of a body and never end it.
      writePost(out, 1, -1);
      writeData(out, 1, 50, false);

      assertEquals(readUntilResponseHeaders(socket.getInputStream()), 1);
      assertTrue(outcome.get(5, TimeUnit.SECONDS) instanceof EOFException, String.valueOf(outcome.get()));
      assertEquals(((EOFException) outcome.get()).getMessage(), "The HTTP/2 stream was reset before the end of the request body.");
    }
  }

  @Test
  public void serverResetFailsBodyRead() throws Exception {
    // Use case: When the server resets a stream whose body exceeds its declared length, the handler reading that body
    // gets an EOFException instead of a clean end of body.
    var reading = new CountDownLatch(1);
    var outcome = new CompletableFuture<>();
    HTTPHandler handler = bodyRecordingHandler(reading, null, outcome);

    try (var server = makeServer("http", handler, sniffListener()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();

      // Send more body than the declared length.
      writePost(out, 1, 5);
      assertTrue(reading.await(5, TimeUnit.SECONDS));
      writeData(out, 1, 10, true);

      assertEquals(readUntilRstStream(socket.getInputStream()), PROTOCOL_ERROR);
      assertTrue(outcome.get(5, TimeUnit.SECONDS) instanceof EOFException, String.valueOf(outcome.get()));
    }
  }

  /**
   * Opens the next stream with a bodyless request and reads until its response arrives, failing if the server sends
   * HEADERS, DATA or RST_STREAM on {@code resetStreamId} first.
   */
  private void assertNextStreamServedWithoutFramesOn(Socket socket, int resetStreamId) throws Exception {
    var out = socket.getOutputStream();
    var in = socket.getInputStream();
    int nextStreamId = resetStreamId + 2;
    writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, nextStreamId);
    out.write(MINIMAL_HPACK_GET);
    out.flush();

    while (true) {
      int[] header = readFrameHeader(in);
      byte[] payload = in.readNBytes(header[3]);
      assertEquals(payload.length, header[3], "EOF while reading a frame payload");
      assertNotEquals(header[0], 0x7, "Unexpected GOAWAY");
      if (header[2] == resetStreamId) {
        assertTrue(header[0] != 0x0 && header[0] != 0x1 && header[0] != 0x3,
            "Unexpected frame type [" + header[0] + "] on the reset stream");
      }
      if (header[0] == 0x1 && header[2] == nextStreamId) {
        return;
      }
    }
  }

  /**
   * A handler whose first call reads the whole request body and completes {@code outcome} with the number of bytes
   * read, or with the exception the read threw. It counts down {@code reading} before the read when that is non-null,
   * and waits for {@code release} before the read when that is non-null. Later calls answer 200.
   */
  private HTTPHandler bodyRecordingHandler(CountDownLatch reading, CountDownLatch release, CompletableFuture<Object> outcome) {
    var calls = new AtomicInteger();
    return (req, res) -> {
      if (calls.incrementAndGet() > 1) {
        res.setStatus(200);
        return;
      }

      if (release != null) {
        release.await();
      }
      if (reading != null) {
        reading.countDown();
      }
      try {
        outcome.complete(req.getInputStream().readAllBytes().length);
      } catch (Throwable t) {
        outcome.complete(t);
        throw t;
      }
      res.setStatus(200);
    };
  }

  private void writeData(OutputStream out, int streamId, int length, boolean endStream) throws Exception {
    writeFrameHeader(out, length, 0x0 /* DATA */, endStream ? 0x1 /* END_STREAM */ : 0, streamId);
    out.write(new byte[length]);
    out.flush();
  }

  /**
   * Writes HEADERS without END_STREAM for a POST. A {@code contentLength} of -1 omits the content-length header.
   */
  private void writePost(OutputStream out, int streamId, int contentLength) throws Exception {
    var block = new ByteArrayOutputStream();
    block.write(new byte[]{(byte) 0x83, (byte) 0x84, (byte) 0x86, (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'});
    if (contentLength != -1) {
      // Literal with incremental indexing, name from static table index 28 (content-length).
      byte[] value = String.valueOf(contentLength).getBytes(StandardCharsets.US_ASCII);
      block.write(0x5c);
      block.write(value.length);
      block.write(value);
    }
    writeFrameHeader(out, block.size(), 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, streamId);
    out.write(block.toByteArray());
    out.flush();
  }

  private void writeRstStream(OutputStream out, int streamId, int errorCode) throws Exception {
    writeFrameHeader(out, 4, 0x3 /* RST_STREAM */, 0, streamId);
    out.write(ByteBuffer.allocate(4).putInt(errorCode).array());
    out.flush();
  }
}
