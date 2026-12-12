/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import java.time.Duration;

import org.lattejava.http.server.internal.h2.HPACKDynamicTable;
import org.lattejava.http.server.internal.h2.HPACKEncoder;

import static org.testng.Assert.*;

/**
 * Tests for a response header block that has to wait for room in the connection's writer queue. A client that reads
 * slower than a handler writes leaves the queue full, and a handler on another stream that then sends its response
 * headers or trailers waits for room. That wait must not hold up the other streams of the connection or the other
 * connections of the server.
 */
public class HTTP2HeaderCommitBackpressureTest extends BaseHTTP2RawTest {
  @DataProvider
  public Object[][] waitingHeaderBlocks() {
    // Whether the header block is the trailers, and whether the client resets the stream during the wait.
    return new Object[][]{
        {false, false},
        {false, true},
        {true, false},
        {true, true}
    };
  }

  @Test(groups = "timeouts")
  public void waiting_header_block_does_not_delay_eviction_of_other_connections() throws Exception {
    // Use case: A connection whose response header block is waiting on a full writer queue doesn't hold up the reaper.
    // Another connection that reaches the maximum connection age during that wait is still evicted on schedule.
    var handler = new BackedUpHandler(false);
    Duration maxAge = Duration.ofSeconds(5);
    // The throughput check is off so the reaper doesn't evict the backed-up connection for its stalled response.
    var server = makeServer("http", handler, sniffListener()).withMaxConnectionAgeDuration(maxAge)
                                                             .withMinimumWriteThroughput(-1)
                                                             .withShutdownDuration(Duration.ofSeconds(2))
                                                             .start();
    // The backed-up connection is opened first, so the reaper checks it before the other one on every pass.
    try (var backedUp = openUnreadConnection(server.getActualPort());
         var other = openH2CConnection(server.getActualPort())) {
      long comesOfAge = System.currentTimeMillis() + maxAge.toMillis();
      other.setSoTimeout(20_000);

      // Fill the writer queue, then start the header block's wait shortly before the other connection comes of age.
      fillWriterQueue(backedUp.getOutputStream(), handler);
      long untilCommit = comesOfAge - 500 - System.currentTimeMillis();
      assertTrue(untilCommit > 0, "Filling the writer queue took too long to start the wait on time");
      Thread.sleep(untilCommit);
      commitHeaderBlock(handler);
      assertTrue(System.currentTimeMillis() < comesOfAge, "The wait started after the other connection came of age");

      // The reaper runs every two seconds, so the eviction follows within that plus some slack.
      assertEquals(readGoaway(other.getInputStream()), new int[]{0, 0x0 /* NO_ERROR */});
      long late = System.currentTimeMillis() - comesOfAge;
      assertTrue(late < 3_250, "The connection was evicted [" + late + "] ms after it reached the maximum age");
    } finally {
      server.close();
    }
  }

  @Test(dataProvider = "waitingHeaderBlocks")
  public void waiting_header_block_does_not_stall_other_streams(boolean trailers, boolean clientResets) throws Exception {
    // Use case: While a response's headers or trailers wait for room in a writer queue that a client which stopped
    // reading has filled, requests on other streams of the connection still reach their handlers without delay, also
    // when the client resets the waiting stream first.
    var handler = new BackedUpHandler(trailers);
    // The throughput check is off so the reaper doesn't evict the connection for its stalled response.
    var server = makeServer("http", handler, sniffListener()).withMinimumWriteThroughput(-1)
                                                             .withShutdownDuration(Duration.ofSeconds(2))
                                                             .start();
    try (var sock = openUnreadConnection(server.getActualPort())) {
      // Fill the writer queue, then have the first stream send the header block that has to wait for room.
      var out = sock.getOutputStream();
      fillWriterQueue(out, handler);
      commitHeaderBlock(handler);

      // Two more requests arrive during the wait. Two, because a frame the reader had already begun handling when the
      // wait started says nothing about the frames behind it.
      long start = System.nanoTime();
      if (clientResets) {
        writeFrameHeader(out, 4, 0x3 /* RST_STREAM */, 0, 1);
        out.write(new byte[]{0, 0, 0, 0x8 /* CANCEL */});
      }
      writeRequest(out, 5, "/probe");
      writeRequest(out, 7, "/probe");
      out.flush();

      boolean handled = handler.probes.await(2, TimeUnit.SECONDS);
      long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      assertTrue(handled, "After [" + millis + "] ms, [" + handler.probes.getCount() + "] of the requests had not reached the handler");
    } finally {
      server.close();
    }
  }

  /**
   * Releases the first stream's handler, whose response then sends the header block that has to wait for room in the
   * full writer queue, and returns once the handler's thread is parked in that wait.
   */
  private void commitHeaderBlock(BackedUpHandler handler) throws Exception {
    handler.release.countDown();
    assertTrue(handler.committing.await(30, TimeUnit.SECONDS), "The handler was never released");
    awaitParked(handler.committer.get());
  }

  /**
   * Opens the stream whose header block will wait and holds its handler, then fills the socket buffers and the writer
   * queue with a second stream's endless response that the client never reads.
   */
  private void fillWriterQueue(OutputStream out, BackedUpHandler handler) throws Exception {
    // The first stream goes as far as it can while the queue still has room.
    writeRequest(out, 1, "/commit");
    out.flush();
    assertTrue(handler.ready.await(30, TimeUnit.SECONDS), "The handler of the first stream never ran");

    writeRequest(out, 3, "/flood");
    out.flush();
    awaitStalled(handler.flooder, handler.written);
  }

  /**
   * Opens an h2c connection for a client that never reads. Its send windows are as large as they go, so only the
   * transport limits a response, and its receive buffer is small and fixed, so a response the transport has stopped
   * stays stopped.
   */
  private Socket openUnreadConnection(int port) throws Exception {
    // Sized before connecting. A buffer the transport sizes on its own can grow later and let the response move again.
    var sock = new Socket();
    sock.setReceiveBufferSize(16 * 1024);
    sock.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));

    var out = sock.getOutputStream();
    out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
    writeFrameHeader(out, 6, 0x4 /* SETTINGS */, 0, 0);
    out.write(new byte[]{0x00, 0x04, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF}); // INITIAL_WINDOW_SIZE
    writeFrameHeader(out, 4, 0x8 /* WINDOW_UPDATE */, 0, 0);
    out.write(ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE - 65_535).array());
    out.flush();
    return sock;
  }

  /** Writes a GET request for {@code path} as one HEADERS frame that ends the stream. */
  private void writeRequest(OutputStream out, int streamId, String path) throws Exception {
    byte[] block = new HPACKEncoder(new HPACKDynamicTable(4096)).encode(List.of(
        new HPACKDynamicTable.HeaderField(":method", "GET"),
        new HPACKDynamicTable.HeaderField(":path", path),
        new HPACKDynamicTable.HeaderField(":scheme", "http"),
        new HPACKDynamicTable.HeaderField(":authority", "localhost")));
    writeFrameHeader(out, block.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, streamId);
    out.write(block);
  }

  /**
   * Serves the three kinds of request these tests send: one whose response is held until the test releases it and then
   * sends a single header block, one whose response never ends, and probes that only record that they were handled.
   */
  private static class BackedUpHandler implements HTTPHandler {
    final AtomicReference<Thread> committer = new AtomicReference<>();
    final CountDownLatch committing = new CountDownLatch(1);
    final AtomicReference<Thread> flooder = new AtomicReference<>();
    final CountDownLatch probes = new CountDownLatch(2);
    final CountDownLatch ready = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final boolean trailers;
    final AtomicLong written = new AtomicLong();

    BackedUpHandler(boolean trailers) {
      this.trailers = trailers;
    }

    @Override
    public void handle(HTTPRequest request, HTTPResponse response) throws Exception {
      response.setStatus(200);
      switch (request.getPath()) {
        case "/commit" -> {
          committer.set(Thread.currentThread());
          if (trailers) {
            // Send the headers and the body now, so that the trailers are all that is left when the handler returns.
            response.setTrailer("x-checksum", "abc");
            var os = response.getOutputStream();
            os.write('a');
            os.flush();
          }

          // Returning sends the one header block that is left: the headers, or the trailers.
          ready.countDown();
          release.await();
          committing.countDown();
        }
        case "/flood" -> {
          flooder.set(Thread.currentThread());
          var os = response.getOutputStream();
          byte[] chunk = new byte[16_384];
          while (true) {
            os.write(chunk);
            os.flush();
            written.addAndGet(chunk.length);
          }
        }
        default -> probes.countDown();
      }
    }
  }
}
