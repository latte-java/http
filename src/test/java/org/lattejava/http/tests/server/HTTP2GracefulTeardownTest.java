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
 * Verifies how an HTTP/2 connection ends at the TCP level once the server has decided to stop it: the client reads
 * every frame the server sent and then a clean end of stream, and the bytes it was still sending when the connection
 * ended do not turn the close into a reset.
 *
 * @author Daniel DeGroff
 */
public class HTTP2GracefulTeardownTest extends BaseHTTP2RawTest {
  /** Minimal HPACK POST: {@code :method POST}, {@code :path /}, {@code :scheme http}, {@code :authority localhost}. */
  private static final byte[] MINIMAL_HPACK_POST = {
      (byte) 0x83, (byte) 0x84, (byte) 0x86, (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'
  };

  @Test
  public void close_ends_cleanly_for_idle_client_starting_an_upload() throws Exception {
    // Use case: A client that starts an upload just as the server shuts down an idle connection reads both GOAWAYs and
    // then a clean end of stream. Its writes are not answered with a reset, and its request is never handled.
    // Spec: RFC 9113 §6.8.
    assertIdleStopEndsCleanly(Stop.ServerShutdown);
  }

  @DataProvider
  public Object[][] idleStops() {
    return new Object[][]{
        {Stop.IdleExpiry},
        {Stop.MaxAge}
    };
  }

  @Test(dataProvider = "idleStops", groups = "timeouts")
  public void idle_stop_ends_cleanly_for_client_starting_an_upload(Stop stop) throws Exception {
    // Use case: A client that starts an upload just as the server stops an idle connection on its own reads the GOAWAY
    // and then a clean end of stream. Its writes are not answered with a reset, and the request it started is never
    // handled.
    assertIdleStopEndsCleanly(stop);
  }

  @DataProvider
  public Object[][] inFlightStops() {
    return new Object[][]{
        {Stop.ServerShutdown},
        {Stop.MaxRequests}
    };
  }

  @Test(dataProvider = "inFlightStops")
  public void stop_ends_cleanly_for_client_sending_on_refused_stream(Stop stop) throws Exception {
    // Use case: A client that keeps sending DATA on a refused stream while the connection drains reads the refusal, the
    // in-flight response and every GOAWAY, then a clean end of stream, and its writes are not answered with a reset.
    // Spec: RFC 9113 §6.8.
    int maxRequests = 10;
    int blockAt = stop == Stop.MaxRequests ? maxRequests : 1;
    var started = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var handled = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      if (handled.incrementAndGet() == blockAt) {
        started.countDown();
        release.await();
      }
      res.setStatus(200);
    };
    var server = makeServer("http", handler, sniffListener()).withShutdownDuration(Duration.ofSeconds(10));
    if (stop == Stop.MaxRequests) {
      server.withMaxRequestsPerConnection(maxRequests);
    }
    server.start();

    Thread closer = null;
    try (var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Complete every request before the one that stays in flight.
      int inFlightStreamId = blockAt * 2 - 1;
      for (int streamId = 1; streamId < inFlightStreamId; streamId += 2) {
        writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, streamId);
        out.write(MINIMAL_HPACK_GET);
        out.flush();
        assertEquals(readUntilResponseHeaders(in), streamId);
      }

      // Open the in-flight stream and wait for its handler.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, inFlightStreamId);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      assertTrue(started.await(10, TimeUnit.SECONDS));

      // The connection starts to drain and says so.
      if (stop == Stop.ServerShutdown) {
        closer = Thread.ofVirtual().start(server::close);
        assertEquals(readGoaway(in), new int[]{Integer.MAX_VALUE, 0x0});
      } else {
        assertEquals(readGoaway(in), new int[]{inFlightStreamId, 0x0});
      }

      // A request with a body opened now is refused.
      int refusedStreamId = inFlightStreamId + 2;
      writeFrameHeader(out, MINIMAL_HPACK_POST.length, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, refusedStreamId);
      out.write(MINIMAL_HPACK_POST);
      out.flush();
      assertEquals(readUntilRstStream(in), 0x7 /* REFUSED_STREAM */);

      // The client keeps uploading on the refused stream while the in-flight stream finishes and the connection ends.
      Ending ending = readToEndWhileSending(sock, refusedStreamId, false, release::countDown);

      assertNull(ending.readFailure(), "The connection did not end cleanly after the frames " + ending.frames());
      assertNull(ending.writeFailure(), "A write was answered with a reset");
      var expected = new ArrayList<>(List.of("HEADERS[" + inFlightStreamId + "]", "DATA[" + inFlightStreamId + "]"));
      if (stop == Stop.ServerShutdown) {
        expected.add("GOAWAY[" + inFlightStreamId + ",0]");
      }
      assertEquals(ending.frames(), expected, "Read the frames " + ending.frames());
      assertEquals(handled.get(), blockAt);

      // The teardown does not hold up the shutdown.
      if (closer != null) {
        assertTrue(closer.join(Duration.ofSeconds(5)), "close() did not return");
      }
    } finally {
      release.countDown();
      server.close();
    }
  }

  @DataProvider
  public Object[][] teardownPoints() {
    return new Object[][]{
        {false},
        {true}
    };
  }

  @Test(dataProvider = "teardownPoints")
  public void teardown_stops_reading_from_client_that_never_stops_sending(boolean handshake) throws Exception {
    // Use case: A client that keeps trickling bytes after the server ended the connection can't hold it open. The
    // server stops reading and releases the connection's worker within a bounded time.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    var server = makeServer("http", handler, sniffListener()).withInstrumenter(instrumenter).start();
    int port = server.getActualPort();
    try (var sock = handshake ? openH2CConnection(port) : new Socket("127.0.0.1", port)) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();

      // Fail the connection with a frame that is complete, so the server is not left waiting for the rest of it.
      if (handshake) {
        writeFrameHeader(out, 4, 0x8 /* WINDOW_UPDATE */, 0, 0);
        out.write(new byte[4]);
      } else {
        out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        writeFrameHeader(out, 8, 0x6 /* PING */, 0, 0);
        out.write(new byte[8]);
      }
      out.flush();
      assertEquals(readUntilGoaway(sock.getInputStream()), 0x1 /* PROTOCOL_ERROR */);

      // Trickle bytes more often than the pause the teardown waits for, until the server lets go of the connection.
      long start = System.nanoTime();
      long deadline = start + TimeUnit.SECONDS.toNanos(5);
      boolean writable = true;
      while (instrumenter.getWorkers() != 0 && System.nanoTime() < deadline) {
        if (writable) {
          try {
            out.write(0);
            out.flush();
          } catch (IOException e) {
            writable = false;
          }
        }
        Thread.sleep(10);
      }

      long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      assertEquals(instrumenter.getWorkers(), 0, "The server was still reading after [" + millis + "] ms");
    } finally {
      server.close();
    }
  }

  /**
   * Opens a connection that never makes a request, waits for the server to stop it by way of {@code stop}, and then
   * plays a client that had not seen the GOAWAY and opens a request with a body.
   */
  private void assertIdleStopEndsCleanly(Stop stop) throws Exception {
    var handled = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handled.incrementAndGet();
      res.setStatus(200);
    };
    var server = makeServer("http", handler, sniffListener()).withShutdownDuration(Duration.ofSeconds(10));
    if (stop == Stop.IdleExpiry) {
      server.withKeepAliveTimeoutDuration(Duration.ofSeconds(1));
    } else if (stop == Stop.MaxAge) {
      server.withMaxConnectionAgeDuration(Duration.ofSeconds(1));
    }
    server.start();

    Thread closer = null;
    try (var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var in = sock.getInputStream();

      // The server stops the connection and names no stream as processed.
      if (stop == Stop.ServerShutdown) {
        closer = Thread.ofVirtual().start(server::close);
        assertEquals(readGoaway(in), new int[]{Integer.MAX_VALUE, 0x0});
      }
      assertEquals(readGoaway(in), new int[]{0, 0x0});

      // The client opens a request with a body and keeps uploading while the connection ends.
      Ending ending = readToEndWhileSending(sock, 1, true, () -> {
      });

      assertNull(ending.readFailure(), "The connection did not end cleanly after the frames " + ending.frames());
      assertNull(ending.writeFailure(), "A write was answered with a reset");
      assertEquals(ending.frames(), List.of(), "Read the frames " + ending.frames());
      assertEquals(handled.get(), 0);

      // The teardown does not hold up the shutdown.
      if (closer != null) {
        assertTrue(closer.join(Duration.ofSeconds(5)), "close() did not return");
      }
    } finally {
      server.close();
    }
  }

  /**
   * Plays a client that is still uploading when the connection ends. A second thread sends a DATA frame on
   * {@code streamId} every millisecond, first opening the stream when {@code openStream} is set. This thread runs
   * {@code trigger}, then reads frames until the connection ends. The upload goes on for a short while after that, the
   * way bytes already on the way do on a real network, and those are the writes a server that closed without lingering
   * answers with a reset.
   *
   * @return The frames read after {@code trigger}, apart from WINDOW_UPDATE, and the failure of either direction.
   */
  private Ending readToEndWhileSending(Socket sock, int streamId, boolean openStream, Runnable trigger)
      throws Exception {
    var out = sock.getOutputStream();
    var in = sock.getInputStream();
    var stopAt = new AtomicLong(Long.MAX_VALUE);
    var writeFailure = new AtomicReference<IOException>();
    Thread sender = Thread.ofPlatform().name("uploading client").start(() -> {
      try {
        if (openStream) {
          writeFrameHeader(out, MINIMAL_HPACK_POST.length, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, streamId);
          out.write(MINIMAL_HPACK_POST);
          out.flush();
        }

        byte[] chunk = new byte[64];
        while (System.nanoTime() < stopAt.get()) {
          writeFrameHeader(out, chunk.length, 0x0 /* DATA */, 0, streamId);
          out.write(chunk);
          out.flush();
          Thread.sleep(1);
        }
      } catch (IOException e) {
        writeFailure.set(e);
      } catch (Exception e) {
        writeFailure.set(new IOException(e));
      }
    });

    trigger.run();

    // Read to the end of the connection. A clean end is an end of stream on a frame boundary.
    var frames = new ArrayList<String>();
    IOException readFailure = null;
    try {
      while (true) {
        byte[] header = in.readNBytes(9);
        if (header.length == 0) {
          break;
        }
        if (header.length < 9) {
          throw new EOFException("The connection ended inside a frame header");
        }

        int length = ((header[0] & 0xFF) << 16) | ((header[1] & 0xFF) << 8) | (header[2] & 0xFF);
        int type = header[3] & 0xFF;
        int frameStreamId = ByteBuffer.wrap(header, 5, 4).getInt() & 0x7FFFFFFF;
        byte[] payload = in.readNBytes(length);
        if (payload.length < length) {
          throw new EOFException("The connection ended inside a frame payload");
        }

        switch (type) {
          case 0x0 -> frames.add("DATA[" + frameStreamId + "]");
          case 0x1 -> frames.add("HEADERS[" + frameStreamId + "]");
          case 0x3 -> frames.add("RST_STREAM[" + frameStreamId + "," + ByteBuffer.wrap(payload).getInt() + "]");
          case 0x7 -> {
            int lastStreamId = ByteBuffer.wrap(payload).getInt() & 0x7FFFFFFF;
            frames.add("GOAWAY[" + lastStreamId + "," + goawayErrorCode(payload) + "]");
          }
          case 0x8 -> {
            // Flow-control credit for the ignored DATA; how much has arrived by now depends on timing.
          }
          default -> frames.add("TYPE[" + type + "]");
        }
      }
    } catch (IOException e) {
      readFailure = e;
    }

    // The bytes still on their way when the connection ended.
    stopAt.set(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(20));
    sender.join();
    return new Ending(frames, readFailure, writeFailure.get());
  }

  public enum Stop {
    IdleExpiry,
    MaxAge,
    MaxRequests,
    ServerShutdown
  }

  private record Ending(List<String> frames, IOException readFailure, IOException writeFailure) {
  }
}
