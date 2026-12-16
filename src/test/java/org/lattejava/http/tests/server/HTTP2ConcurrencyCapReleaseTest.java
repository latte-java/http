/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.server.internal.h2.HPACKDynamicTable;
import org.lattejava.http.server.internal.h2.HPACKEncoder;
import org.lattejava.http.server.internal.h2.HTTP2Frame;
import org.lattejava.http.server.internal.h2.HTTP2OutputProtocol;
import org.lattejava.http.server.internal.h2.HTTP2OutputStream;
import org.lattejava.http.server.internal.h2.HTTP2Settings;
import org.lattejava.http.server.internal.h2.HTTP2Stream;
import org.lattejava.http.server.internal.h2.HTTP2StreamRegistry;
import org.lattejava.http.server.internal.h2.HTTP2Window;
import org.lattejava.http.server.internal.h2.HTTP2WriterThread;

import static org.testng.Assert.*;

/**
 * RFC 9113 §5.1.2 — a stream stops counting toward MAX_CONCURRENT_STREAMS the moment it transitions to CLOSED, which
 * for a request the client half-closed happens when the server <em>sends</em> the frame bearing END_STREAM. The
 * client may legitimately open a replacement stream as soon as that frame arrives; the server must not refuse it just
 * because the handler thread has not finished its post-response bookkeeping.
 */
public class HTTP2ConcurrencyCapReleaseTest extends BaseHTTP2RawTest {
  /**
   * The handler completes its response (END_STREAM on the wire) and then stays busy. A new stream opened by the
   * client after receiving the full response must be accepted, not RST_STREAM(REFUSED_STREAM) — the completed
   * stream's slot is free even though its handler thread is still running.
   */
  @Test(timeOut = 15_000)
  public void completed_response_releases_concurrency_slot_before_handler_returns() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    CountDownLatch release = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      res.getOutputStream().close(); // END_STREAM is enqueued for the wire here
      try {
        release.await(10, TimeUnit.SECONDS); // hold the handler thread so its cleanup cannot run
      } catch (InterruptedException ignore) {
      }
    };
    try (var server = makeServer("http", handler, listener).withHTTP2(h2 -> h2.withMaxConcurrentStreams(1)).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        var in = sock.getInputStream();
        sock.setSoTimeout(5000);

        // Stream 1: complete request. The response finishes on the wire while the handler thread stays parked.
        writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1, 0x4 | 0x1 /* END_HEADERS|END_STREAM */, 1);
        out.write(MINIMAL_HPACK_GET);
        out.flush();
        readUntilEndStream(in, 1);

        // Stream 3: the client has the complete response for stream 1, so by its (correct) accounting the cap of 1
        // has a free slot. The server must accept this stream.
        writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1, 0x4 | 0x1, 3);
        out.write(MINIMAL_HPACK_GET);
        out.flush();

        while (true) {
          int[] frame = readFrameHeader(in);
          int type = frame[0];
          int flags = frame[1];
          int streamId = frame[2];
          byte[] payload = in.readNBytes(frame[3]);
          if (type == 0x3 && streamId == 3) {
            int code = ((payload[0] & 0xFF) << 24) | ((payload[1] & 0xFF) << 16) | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
            fail("Stream 3 was reset (error code [" + code + "]) but the cap slot from the completed stream 1 should have been free");
          }
          if (type == 0x7) {
            fail("Connection error (GOAWAY) while waiting for the stream 3 response");
          }
          if (type == 0x1 && streamId == 3) {
            break; // Response HEADERS for stream 3 — the slot was released correctly.
          }
          assertTrue((flags & 0x1) == 0 || streamId == 1, "Unexpected END_STREAM on stream [" + streamId + "]");
        }
      } finally {
        release.countDown();
      }
    }
  }

  @DataProvider
  public Object[][] finalFrames() {
    return new Object[][]{
        {0, false},  // Empty close: a lone zero-length DATA frame.
        {5, false},  // Fits one DATA frame: the fast path.
        {40, false}, // Larger than a DATA frame: the fragment loop.
        {0, true}    // Trailers: a HEADERS frame.
    };
  }

  @Test
  public void open_request_keeps_its_slot_after_response_ends() throws Exception {
    // Use case: A stream whose response ended while the client is still sending the request is half-closed, so it
    // still counts toward the limit and a new stream at the cap is refused. Spec: RFC 9113 §5.1.2.
    var settings = HTTP2Settings.defaults().withMaxConcurrentStreams(1);
    var registry = new HTTP2StreamRegistry(settings, HTTP2Settings.defaults(), null);
    var stream = new HTTP2Stream(1, HTTP2Stream.State.OPEN, false, 65535, 65535, null, registry);
    assertTrue(stream.open());

    var os = new HTTP2OutputStream(stream, HTTP2WriterThread.forQueue(new LinkedBlockingQueue<>()), 16);
    os.close();

    assertEquals(stream.state(), HTTP2Stream.State.HALF_CLOSED_LOCAL);
    assertFalse(new HTTP2Stream(3, HTTP2Stream.State.IDLE, false, 65535, 65535, null, registry).open());
  }

  @Test(dataProvider = "finalFrames")
  public void replacement_stream_opens_as_soon_as_final_frame_is_queued(int size, boolean trailers) throws Exception {
    // Use case: A client at the concurrency limit that reads a response's final frame and opens a replacement before
    // the handler's thread has taken the finished stream out of the roster gets the new stream, not a refusal.
    // Spec: RFC 9113 §5.1.2.
    var settings = HTTP2Settings.defaults().withMaxConcurrentStreams(1);
    var registry = new HTTP2StreamRegistry(settings, HTTP2Settings.defaults(), null);
    var stream = new HTTP2Stream(1, HTTP2Stream.State.HALF_CLOSED_REMOTE, false, 65535, 65535, null, registry);
    assertTrue(stream.open());

    // A writer queue that opens the replacement the moment the END_STREAM frame is in it, which is where the reader
    // thread opens it when the writer and the client are faster than the handler's thread.
    var replacement = new HTTP2Stream(3, HTTP2Stream.State.IDLE, false, 65535, 65535, null, registry);
    var replacementOpened = new ArrayList<Boolean>();
    var finishedStillLive = new ArrayList<Boolean>();
    var queue = new LinkedBlockingQueue<HTTP2Frame>() {
      @Override
      public boolean offer(HTTP2Frame frame, long timeout, TimeUnit unit) throws InterruptedException {
        boolean queued = super.offer(frame, timeout, unit);
        openReplacement(frame);
        return queued;
      }

      @Override
      public void put(HTTP2Frame frame) throws InterruptedException {
        super.put(frame);
        openReplacement(frame);
      }

      private void openReplacement(HTTP2Frame frame) {
        if ((frame.flags() & HTTP2Frame.FLAG_END_STREAM) != 0) {
          finishedStillLive.add(registry.live(stream.streamId()) != null);
          replacementOpened.add(replacement.open());
        }
      }
    };

    // End the response with a DATA frame or with trailers.
    var writer = HTTP2WriterThread.forQueue(queue);
    if (trailers) {
      var response = new HTTPResponse();
      response.setTrailer("x-checksum", "abc");
      new HTTP2OutputProtocol(response, stream, new HPACKEncoder(new HPACKDynamicTable(4096)), writer,
          new HTTP2Window(65535), HTTP2Settings.defaults(), new Throughput(0, 0)).commitTrailers();
    } else {
      var os = new HTTP2OutputStream(stream, writer, 16);
      os.write(new byte[size]);
      os.close();
    }

    // The finished stream was still in the roster when its final frame was queued, and the replacement opened anyway.
    assertEquals(finishedStillLive, List.of(true));
    assertEquals(replacementOpened, List.of(true));
    assertNull(registry.live(stream.streamId()));
    assertNotNull(registry.live(replacement.streamId()));
  }

  /**
   * Drains frames until one bearing END_STREAM arrives on {@code streamId} — the point at which the response is
   * complete from the client's perspective.
   */
  private void readUntilEndStream(InputStream in, int streamId) throws Exception {
    while (true) {
      int[] frame = readFrameHeader(in);
      in.readNBytes(frame[3]);
      boolean endStream = (frame[0] == 0x0 || frame[0] == 0x1) && (frame[1] & 0x1) != 0;
      if (endStream && frame[2] == streamId) {
        return;
      }
    }
  }
}
