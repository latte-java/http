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
  // How long a client keeps sending after it reads the end of the connection. The long tail runs well past the quiet
  // period the server waits for, so the server has to keep reading for as long as bytes arrive.
  private static final int LONG_TAIL_MILLIS = 1_500;
  /** Minimal HPACK POST: {@code :method POST}, {@code :path /}, {@code :scheme http}, {@code :authority localhost}. */
  private static final byte[] MINIMAL_HPACK_POST = {
      (byte) 0x83, (byte) 0x84, (byte) 0x86, (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'
  };
  // The short tail ends inside the server's quiet period.
  private static final int SHORT_TAIL_MILLIS = 20;
  // Large enough that the end of the body is still in the server's socket buffers when the connection is stopped.
  private static final int SLOW_READER_BODY = 4 * 1024 * 1024;

  @Test(dataProvider = "idleShutdowns")
  public void close_ends_cleanly_for_idle_client_starting_an_upload(boolean tls, int tailMillis) throws Exception {
    // Use case: A client that starts an upload just as the server shuts down an idle connection reads both GOAWAYs and
    // then a clean end of stream. Its writes are not answered with a reset, and its request is never handled.
    // Spec: RFC 9113 §6.8.
    assertIdleStopEndsCleanly(Stop.ServerShutdown, tls, tailMillis);
  }

  @Test(dataProvider = "schemes")
  public void close_ends_silent_client_after_quiet_period(String scheme) throws Exception {
    // Use case: A client that neither sends nor closes when the server shuts down an idle connection reads both GOAWAYs
    // and the end of stream. The server waits one quiet period for it and then ends the connection on its own, so
    // close() returns after that period and the connection's worker is released.
    boolean tls = scheme.equals("https");
    var instrumenter = new ThreadSafeCountingInstrumenter();
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    var server = makeServer(scheme, handler, listener(tls)).withInstrumenter(instrumenter)
                                                         .withShutdownDuration(Duration.ofSeconds(10))
                                                         .start();
    try (var sock = open(server.getActualPort(), tls)) {
      sock.setSoTimeout(10_000);
      var in = sock.getInputStream();

      // Shut the server down and read to the end of the connection without sending or closing.
      long start = System.nanoTime();
      Thread closer = Thread.ofVirtual().start(server::close);
      assertEquals(readGoaway(in), new int[]{Integer.MAX_VALUE, 0x0});
      assertEquals(readGoaway(in), new int[]{0, 0x0});
      assertEquals(in.readNBytes(9).length, 0);

      // close() waited one quiet period for the client, and no longer.
      assertTrue(closer.join(Duration.ofSeconds(5)), "close() did not return");
      long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      assertTrue(millis >= 1_000, "close() returned after [" + millis + "] ms");
      awaitNoWorkers(instrumenter, 5_000);
    } finally {
      server.close();
    }
  }

  @Test(dataProvider = "tails")
  public void connection_error_ends_cleanly_for_client_starting_an_upload(int tailMillis) throws Exception {
    // Use case: A client that starts an upload just as the server ends the connection for a connection error reads the
    // GOAWAY with the error code and then a clean end of stream. Its writes are not answered with a reset, and its
    // request is never handled.
    // Spec: RFC 9113 §5.4.1.
    assertIdleStopEndsCleanly(Stop.ConnectionError, false, tailMillis);
  }

  @Test(groups = "timeouts")
  public void eviction_closes_connection_whose_writer_is_stuck() throws Exception {
    // Use case: A connection evicted while its writer is blocked on a client that stopped reading is closed without
    // waiting for the writer to flush, and its worker is released.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var started = new CountDownLatch(1);
    HTTPHandler handler = (_, res) -> {
      started.countDown();
      res.setStatus(200);
      var os = res.getOutputStream();
      byte[] chunk = new byte[16_384];
      while (true) {
        os.write(chunk);
        os.flush();
      }
    };
    // A write throughput floor no stalled connection can meet, so the reaper evicts it on an early pass.
    var server = makeServer("http", handler, sniffListener()).withInstrumenter(instrumenter)
                                                             .withMinimumWriteThroughput(100 * 1024 * 1024)
                                                             .start();
    try (var sock = new Socket("127.0.0.1", server.getActualPort())) {
      // Open the connection with send windows so large that only the transport limits the response.
      var out = sock.getOutputStream();
      out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      writeFrameHeader(out, 6, 0x4 /* SETTINGS */, 0, 0);
      out.write(new byte[]{0x00, 0x04, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}); // INITIAL_WINDOW_SIZE
      writeFrameHeader(out, 4, 0x8 /* WINDOW_UPDATE */, 0, 0);
      out.write(ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE - 65_535).array());

      // Request a response and never read it: the socket buffers fill, then the writer queue, then the handler waits.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      assertTrue(started.await(10, TimeUnit.SECONDS));

      // The eviction gives up on the writer and closes the socket.
      awaitNoWorkers(instrumenter, 30_000);
      assertEquals(instrumenter.getClosedConnections(), 1);
    } finally {
      server.close();
    }
  }

  @Test
  public void frame_error_during_linger_is_not_counted_as_closed_connection() throws Exception {
    // Use case: A malformed frame that arrives after the server ended the connection gracefully is not processed, so
    // it is not counted as a connection closed because of a fault.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    var server = makeServer("http", handler, sniffListener()).withInstrumenter(instrumenter)
                                                             .withShutdownDuration(Duration.ofSeconds(10))
                                                             .start();
    try (var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Shut the server down and read to the end of the connection.
      Thread closer = Thread.ofVirtual().start(server::close);
      assertEquals(readGoaway(in), new int[]{Integer.MAX_VALUE, 0x0});
      assertEquals(readGoaway(in), new int[]{0, 0x0});
      assertEquals(in.readNBytes(9).length, 0);

      // Send a frame with an invalid length while the server is still reading. A slow machine can only make this pass
      // without checking, because the server stops reading after its quiet period.
      writeFrameHeader(out, 4, 0x6 /* PING */, 0, 0);
      out.write(new byte[4]);
      out.flush();

      assertTrue(closer.join(Duration.ofSeconds(5)), "close() did not return");
      awaitNoWorkers(instrumenter, 5_000);
      assertEquals(instrumenter.getClosedConnections(), 0);
    } finally {
      server.close();
    }
  }

  @DataProvider
  public Object[][] idleShutdowns() {
    return new Object[][]{
        {false, SHORT_TAIL_MILLIS},
        {false, LONG_TAIL_MILLIS},
        {true, LONG_TAIL_MILLIS}
    };
  }

  @DataProvider
  public Object[][] idleStops() {
    return new Object[][]{
        {Stop.IdleExpiry, SHORT_TAIL_MILLIS},
        {Stop.IdleExpiry, LONG_TAIL_MILLIS},
        {Stop.MaxAge, SHORT_TAIL_MILLIS},
        {Stop.MaxAge, LONG_TAIL_MILLIS}
    };
  }

  @Test(dataProvider = "idleStops", groups = "timeouts")
  public void idle_stop_ends_cleanly_for_client_starting_an_upload(Stop stop, int tailMillis) throws Exception {
    // Use case: A client that starts an upload just as the server stops an idle connection on its own reads the GOAWAY
    // and then a clean end of stream. Its writes are not answered with a reset, and its request is never handled.
    assertIdleStopEndsCleanly(stop, false, tailMillis);
  }

  @DataProvider
  public Object[][] inFlightStops() {
    return new Object[][]{
        {Stop.ServerShutdown, false, SHORT_TAIL_MILLIS},
        {Stop.ServerShutdown, false, LONG_TAIL_MILLIS},
        {Stop.MaxRequests, false, SHORT_TAIL_MILLIS},
        {Stop.MaxRequests, false, LONG_TAIL_MILLIS},
        {Stop.MaxRequests, true, LONG_TAIL_MILLIS}
    };
  }

  @DataProvider
  public Object[][] slowReaderStops() {
    return new Object[][]{
        {Stop.MaxRequests},
        {Stop.ServerShutdown}
    };
  }

  @Test(dataProvider = "slowReaderStops")
  public void slow_reader_reads_whole_response_before_connection_ends(Stop stop) throws Exception {
    // Use case: A client that reads the last response slowly and returns flow-control credit as it goes reads the whole
    // body, every GOAWAY and then a clean end of stream when the server stops the connection behind that response.
    // Spec: RFC 9112 §9.6 describes the reset that loses the end of the response.
    int maxRequests = 10;
    int lastAt = stop == Stop.MaxRequests ? maxRequests : 1;
    int lastStreamId = lastAt * 2 - 1;
    var written = new CountDownLatch(1);
    var handled = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      if (handled.incrementAndGet() != lastAt) {
        return;
      }

      var os = res.getOutputStream();
      byte[] chunk = new byte[16_384];
      for (int i = 0; i < SLOW_READER_BODY / chunk.length; i++) {
        os.write(chunk);
      }
      os.close();
      written.countDown();
    };
    var server = makeServer("http", handler, sniffListener());
    server.withShutdownDuration(Duration.ofSeconds(60));
    if (stop == Stop.MaxRequests) {
      server.withMaxRequestsPerConnection(maxRequests);
    }
    server.start();

    Thread closer = null;
    try (var sock = openH2CConnection(server.getActualPort(), 64 * 1024)) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Send windows so large that only the transport limits the response.
      writeFrameHeader(out, 6, 0x4 /* SETTINGS */, 0, 0);
      out.write(new byte[]{0x00, 0x04, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}); // INITIAL_WINDOW_SIZE
      writeFrameHeader(out, 4, 0x8 /* WINDOW_UPDATE */, 0, 0);
      out.write(ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE - 65_535).array());

      // Complete every request before the last one.
      int endHeadersAndStream = 0x4 | 0x1;
      for (int streamId = 1; streamId < lastStreamId; streamId += 2) {
        writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, endHeadersAndStream, streamId);
        out.write(MINIMAL_HPACK_GET);
        out.flush();
        assertEquals(readUntilResponseHeaders(in), streamId);
      }

      // Request the large response. A shutdown starts once the handler has written all of it.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, endHeadersAndStream, lastStreamId);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      if (stop == Stop.ServerShutdown) {
        closer = Thread.ofVirtual().start(() -> {
          try {
            written.await();
          } catch (InterruptedException e) {
            return;
          }
          server.close();
        });
      }

      // Read at about 1 MB/s and return the credit for every 128 KiB read, as a proxy in front of a slow client does.
      long body = 0;
      long unacknowledged = 0;
      boolean endStream = false;
      var goaways = new ArrayList<String>();
      IOException failure = null;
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

          if (type == 0x0 && frameStreamId == lastStreamId) {
            body += length;
            endStream |= (header[4] & 0x1) != 0;
            unacknowledged += length;
            if (unacknowledged >= 128 * 1024 && !endStream) {
              byte[] increment = ByteBuffer.allocate(4).putInt((int) unacknowledged).array();
              writeFrameHeader(out, 4, 0x8 /* WINDOW_UPDATE */, 0, 0);
              out.write(increment);
              writeFrameHeader(out, 4, 0x8 /* WINDOW_UPDATE */, 0, lastStreamId);
              out.write(increment);
              out.flush();
              unacknowledged = 0;
            }
            Thread.sleep(length / 1024);
          } else if (type == 0x7) {
            int goawayStreamId = ByteBuffer.wrap(payload).getInt() & 0x7FFFFFFF;
            goaways.add("GOAWAY[" + goawayStreamId + "," + goawayErrorCode(payload) + "]");
          }
        }
      } catch (IOException e) {
        failure = e;
      }

      assertNull(failure, "The connection did not end cleanly after [" + body + "] bytes of the body");
      assertEquals(body, SLOW_READER_BODY);
      assertTrue(endStream, "The body did not end its stream");
      List<String> expected = stop == Stop.ServerShutdown
          ? List.of("GOAWAY[" + Integer.MAX_VALUE + ",0]", "GOAWAY[" + lastStreamId + ",0]")
          : List.of("GOAWAY[" + lastStreamId + ",0]");
      assertEquals(goaways, expected);

      if (closer != null) {
        assertTrue(closer.join(Duration.ofSeconds(10)), "close() did not return");
      }
    } finally {
      server.close();
    }
  }

  @Test(dataProvider = "inFlightStops")
  public void stop_ends_cleanly_for_client_sending_on_refused_stream(Stop stop, boolean tls, int tailMillis)
      throws Exception {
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
    var server = makeServer(tls ? "https" : "http", handler, listener(tls));
    server.withShutdownDuration(Duration.ofSeconds(10));
    if (stop == Stop.MaxRequests) {
      server.withMaxRequestsPerConnection(maxRequests);
    }
    server.start();

    Thread closer = null;
    try (var sock = open(server.getActualPort(), tls)) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // Complete every request before the one that stays in flight.
      int endHeadersAndStream = 0x4 | 0x1;
      int inFlightStreamId = blockAt * 2 - 1;
      for (int streamId = 1; streamId < inFlightStreamId; streamId += 2) {
        writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, endHeadersAndStream, streamId);
        out.write(MINIMAL_HPACK_GET);
        out.flush();
        assertEquals(readUntilResponseHeaders(in), streamId);
      }

      // Open the in-flight stream and wait for its handler.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, endHeadersAndStream, inFlightStreamId);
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
      Upload upload = startUpload(sock, refusedStreamId, false);
      release.countDown();
      Ending ending = readToEnd(sock, upload, tailMillis);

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
        assertTrue(closer.join(Duration.ofSeconds(10)), "close() did not return");
      }
    } finally {
      release.countDown();
      server.close();
    }
  }

  @DataProvider
  public Object[][] tails() {
    return new Object[][]{
        {SHORT_TAIL_MILLIS},
        {LONG_TAIL_MILLIS}
    };
  }

  @DataProvider
  public Object[][] teardownPoints() {
    return new Object[][]{
        {false},
        {true}
    };
  }

  @Test(dataProvider = "teardownPoints", groups = "timeouts")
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
      long deadline = start + TimeUnit.SECONDS.toNanos(40);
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
   * Opens a connection that never makes a request, has the server stop it by way of {@code stop}, and then plays a
   * client whose request with a body was already on its way.
   */
  private void assertIdleStopEndsCleanly(Stop stop, boolean tls, int tailMillis) throws Exception {
    var handled = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handled.incrementAndGet();
      res.setStatus(200);
    };
    var server = makeServer(tls ? "https" : "http", handler, listener(tls));
    server.withShutdownDuration(Duration.ofSeconds(10));
    if (stop == Stop.IdleExpiry) {
      server.withKeepAliveTimeoutDuration(Duration.ofSeconds(1));
    } else if (stop == Stop.MaxAge) {
      server.withMaxConnectionAgeDuration(Duration.ofSeconds(1));
    }
    server.start();

    Thread closer = null;
    try (var sock = open(server.getActualPort(), tls)) {
      sock.setSoTimeout(10_000);
      var in = sock.getInputStream();

      // The client's sender is ready before the server stops, so that it sends the moment the connection ends. The
      // server reads for only a short quiet period after that, and starting a thread must not use it up.
      Upload upload = startUpload(sock, 1, true);

      // The server stops the connection and names no stream as processed.
      int errorCode = 0x0;
      if (stop == Stop.ServerShutdown) {
        closer = Thread.ofVirtual().start(server::close);
        assertEquals(readGoaway(in), new int[]{Integer.MAX_VALUE, 0x0});
      } else if (stop == Stop.ConnectionError) {
        // A WINDOW_UPDATE on the connection with an increment of zero. The sender is still waiting, so this thread has
        // the output to itself.
        var out = sock.getOutputStream();
        writeFrameHeader(out, 4, 0x8 /* WINDOW_UPDATE */, 0, 0);
        out.write(new byte[4]);
        out.flush();
        errorCode = 0x1; // PROTOCOL_ERROR
      }
      assertEquals(readGoaway(in), new int[]{0, errorCode});

      // The client reads the end of the connection, and the request it had sent arrives at the server after that.
      Ending ending = readToEnd(sock, upload, tailMillis);

      assertNull(ending.readFailure(), "The connection did not end cleanly after the frames " + ending.frames());
      assertNull(ending.writeFailure(), "A write was answered with a reset");
      assertEquals(ending.frames(), List.of(), "Read the frames " + ending.frames());
      assertEquals(handled.get(), 0);

      // The teardown does not hold up the shutdown.
      if (closer != null) {
        assertTrue(closer.join(Duration.ofSeconds(10)), "close() did not return");
      }
    } finally {
      server.close();
    }
  }

  /**
   * Waits until the server has released every connection worker, which it does after closing the connection's socket.
   */
  private void awaitNoWorkers(ThreadSafeCountingInstrumenter instrumenter, long timeoutMillis) throws Exception {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
    while (instrumenter.getWorkers() != 0 && System.nanoTime() < deadline) {
      Thread.sleep(10);
    }
    assertEquals(instrumenter.getWorkers(), 0);
  }

  /** A loopback listener on an OS-assigned port: TLS with ALPN, or cleartext that sniffs for the h2c preface. */
  private HTTPListenerConfiguration listener(boolean tls) {
    if (!tls) {
      return sniffListener();
    }

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    return new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
  }

  /**
   * Opens an HTTP/2 connection. Over TLS the tests need TLS 1.3, where a client that has read the server's
   * close_notify can go on writing. With TLS 1.2 the client's own socket refuses to.
   */
  private Socket open(int port, boolean tls) throws Exception {
    if (!tls) {
      return openH2CConnection(port);
    }

    SSLSocket sock = openH2TLSConnection(port);
    assertEquals(sock.getSession().getProtocol(), "TLSv1.3");
    return sock;
  }

  /**
   * Reads frames until the connection ends, then lets {@code upload} go on for {@code tailMillis}, the way bytes
   * already on the way do on a real network. Those are the writes a server that closed without lingering answers with
   * a reset.
   *
   * @return The frames read, apart from WINDOW_UPDATE, and the failure of either direction.
   */
  private Ending readToEnd(Socket sock, Upload upload, int tailMillis) throws Exception {
    var in = sock.getInputStream();

    // A clean end is an end of stream on a frame boundary.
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
    upload.stopAt().set(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(tailMillis));
    upload.ended().countDown();
    upload.thread().join();
    return new Ending(frames, readFailure, upload.failure().get());
  }

  /**
   * Starts a client upload on a second thread, which sends a DATA frame on {@code streamId} every millisecond until
   * {@link #readToEnd} stops it. Returns once that thread is running.
   *
   * @param afterEnd When set, the thread waits until the end of the connection has been read, and then opens the
   *                 stream before it sends DATA. The server has sent everything by then, so the request can't be
   *                 mistaken for one that arrived before the server stopped.
   */
  private Upload startUpload(Socket sock, int streamId, boolean afterEnd) throws Exception {
    var out = sock.getOutputStream();
    var running = new CountDownLatch(1);
    var ended = new CountDownLatch(1);
    var stopAt = new AtomicLong(Long.MAX_VALUE);
    var failure = new AtomicReference<IOException>();
    Thread thread = Thread.ofPlatform().name("uploading client").daemon().start(() -> {
      try {
        running.countDown();
        if (afterEnd) {
          ended.await();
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
        failure.set(e);
      } catch (Exception e) {
        failure.set(new IOException(e));
      }
    });
    assertTrue(running.await(10, TimeUnit.SECONDS));
    return new Upload(thread, ended, stopAt, failure);
  }

  public enum Stop {
    ConnectionError,
    IdleExpiry,
    MaxAge,
    MaxRequests,
    ServerShutdown
  }

  private record Ending(List<String> frames, IOException readFailure, IOException writeFailure) {
  }

  private record Upload(Thread thread, CountDownLatch ended, AtomicLong stopAt, AtomicReference<IOException> failure) {
  }
}
