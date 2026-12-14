/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import java.time.Duration;

import org.lattejava.http.server.internal.h2.HTTP2Frame;
import org.lattejava.http.server.internal.h2.HTTP2FrameWriter;
import org.lattejava.http.server.internal.h2.HTTP2WriterThread;

import static org.testng.Assert.*;

/**
 * Tests for the limit on how long a frame waits for room in a connection's writer queue. A client with large
 * flow-control windows that reads slower than a handler writes keeps the queue full, and every frame the server sends
 * besides the response body, such as a PING acknowledgment, then waits for room. The limit ends the connection of a
 * client that takes nothing. A client that is still reading is left to the minimum write throughput.
 */
public class HTTP2WriterQueueLimitTest extends BaseHTTP2RawTest {
  // The production default of the minimum write throughput, in bytes per second.
  private static final int WRITE_FLOOR = 16 * 1024;

  @Test(dataProvider = "waitsThatGiveUp", groups = "timeouts")
  public void frame_gives_up_at_limit(Duration writeTime, boolean stop) throws Exception {
    // Use case: A frame that waits for room while the writer writes nothing gives up at the writer's limit and closes
    // the writer. The request to stop the writer gives up at the limit even while the writer is still writing, so a
    // slow client can't hold up the end of its connection.
    var writing = new CountDownLatch(1);
    var out = new OutputStream() {
      @Override
      public void write(int b) throws IOException {
        write(new byte[]{(byte) b}, 0, 1);
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        writing.countDown();
        try {
          Thread.sleep(writeTime);
        } catch (InterruptedException e) {
          throw new InterruptedIOException();
        }
      }
    };
    var queue = new LinkedBlockingQueue<HTTP2Frame>(128);
    var writer = new HTTP2WriterThread(new HTTP2FrameWriter(out, new byte[9 + 16_384]), new Thread(), queue);
    var frame = new HTTP2Frame.DataFrame(1, 0, new byte[1]);

    // Fill the queue, start the writer, and fill the room its first batch left. Writing that batch outlasts the limit.
    while (queue.offer(frame)) {
    }
    Thread thread = Thread.ofVirtual().start(writer);
    try {
      assertTrue(writing.await(10, TimeUnit.SECONDS), "The writer never wrote");
      while (queue.offer(frame)) {
      }

      long start = System.nanoTime();
      assertFalse(stop ? writer.requestStop() : writer.enqueueOrCloseWriter(frame));
      long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      assertTrue(millis >= 5_000 && millis < 7_000, "The frame gave up after [" + millis + "] ms");
      assertTrue(writer.isClosed());
    } finally {
      thread.interrupt();
    }
  }

  @Test(groups = "timeouts")
  public void slow_reader_above_write_floor_keeps_connection() throws Exception {
    // Use case: A client with large windows that reads a response slowly, but several times faster than the minimum
    // write throughput, keeps its connection while its PINGs wait for room in the full writer queue. It receives the
    // whole response and an acknowledgment of every PING.
    int chunks = 512;
    byte[] chunk = new byte[16_384];
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      var os = res.getOutputStream();
      for (int i = 0; i < chunks; i++) {
        os.write(chunk);
        os.flush();
      }
    };
    try (var server = makeServer("http", handler, sniffListener()).withMinimumWriteThroughput(WRITE_FLOOR).start();
         var sock = openLargeWindowConnection(server.getActualPort())) {
      sock.setSoTimeout(20_000);
      var in = new ThrottledInputStream(sock.getInputStream());
      var out = sock.getOutputStream();
      writeRequest(out);

      // Read slowly, sending a PING now and then, for long enough that one of them waits for room for longer than the
      // writer's limit. Then read the rest at full speed.
      in.limit(4 * WRITE_FLOOR);
      long slowUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(14);
      long nextPing = System.nanoTime();
      int pings = 0;
      int acks = 0;
      long received = 0;
      boolean ended = false;
      while (!ended || acks < pings) {
        long now = System.nanoTime();
        if (now >= slowUntil) {
          in.limit(0);
        } else if (now >= nextPing) {
          writePing(out);
          pings++;
          nextPing = now + TimeUnit.SECONDS.toNanos(2);
        }

        int[] header = readFrameHeader(in);
        byte[] payload = in.readNBytes(header[3]);
        assertEquals(payload.length, header[3], "EOF while reading a frame payload");
        assertNotEquals(header[0], 0x7, "The server sent a GOAWAY");
        if (header[0] == 0x0 && header[2] == 1) {
          received += payload.length;
          ended = (header[1] & 0x1) != 0;
        } else if (header[0] == 0x6 && (header[1] & 0x1) != 0) {
          acks++;
        }
      }
      assertEquals(received, (long) chunks * chunk.length);

      // The connection is still served.
      assertPingAcked(sock);
    }
  }

  @Test(groups = "timeouts")
  public void slow_reader_below_write_floor_is_evicted() throws Exception {
    // Use case: A client with large windows that keeps reading, but slower than the minimum write throughput, is
    // evicted while its PING waits for room in the full writer queue, and the handler writing to it is released.
    long floor = 1024 * 1024;
    var handlerThread = new AtomicReference<Thread>();
    var released = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      handlerThread.set(Thread.currentThread());
      res.setStatus(200);
      var os = res.getOutputStream();
      byte[] chunk = new byte[16_384];
      try {
        while (true) {
          os.write(chunk);
          os.flush();
        }
      } finally {
        released.countDown();
      }
    };
    var instrumenter = new CountingInstrumenter();
    try (var server = makeServer("http", handler, sniffListener()).withInstrumenter(instrumenter)
                                                                  .withMinimumWriteThroughput(floor)
                                                                  .start();
         var sock = openLargeWindowConnection(server.getActualPort())) {
      sock.setSoTimeout(20_000);
      var in = new ThrottledInputStream(sock.getInputStream());
      var out = sock.getOutputStream();
      writeRequest(out);

      // Once the handler waits on the full queue, send the PING whose acknowledgment has to wait for room as well.
      in.limit(floor / 16);
      byte[] discard = new byte[4096];
      while (handlerThread.get() == null || handlerThread.get().getState() != Thread.State.WAITING) {
        assertTrue(in.read(discard) != -1, "The connection ended before the writer queue filled");
      }
      writePing(out);

      // Keep reading below the floor until the server ends the connection.
      long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
      try {
        while (released.getCount() > 0 && System.nanoTime() < deadline && in.read(discard) != -1) {
        }
      } catch (IOException ignore) {
        // The server closed the connection under the read.
      }
      assertTrue(released.await(10, TimeUnit.SECONDS), "The handler was never released");
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  @DataProvider
  public Object[][] waitsThatGiveUp() {
    // How long each write by the writer takes, and whether the frame that waits is the request to stop the writer.
    return new Object[][]{
        {Duration.ofDays(1), false},
        {Duration.ofMillis(200), true}
    };
  }

  /**
   * Opens an h2c connection whose send windows are as large as they go, so only the transport limits a response, and
   * whose receive buffer is small and fixed, so a response backs up into the server as soon as the client reads slower
   * than the handler writes. The server's handshake frames are left unread.
   */
  private Socket openLargeWindowConnection(int port) throws Exception {
    // Sized before connecting. A buffer the transport sizes on its own can grow later.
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

  private void writePing(OutputStream out) throws Exception {
    writeFrameHeader(out, 8, 0x6 /* PING */, 0, 0);
    out.write(new byte[8]);
    out.flush();
  }

  private void writeRequest(OutputStream out) throws Exception {
    writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1);
    out.write(MINIMAL_HPACK_GET);
    out.flush();
  }

  /**
   * Reads from a socket at a steady limited rate, in small steps, the way a slow link delivers a response.
   */
  private static final class ThrottledInputStream extends InputStream {
    private final InputStream in;
    private long bytesPerSecond;
    private long start;
    private long taken;

    private ThrottledInputStream(InputStream in) {
      this.in = in;
    }

    @Override
    public int read() throws IOException {
      byte[] b = new byte[1];
      return read(b, 0, 1) == -1 ? -1 : b[0] & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      if (bytesPerSecond > 0) {
        // Each step is a sixteenth of a second of the rate, taken no sooner than the rate allows.
        len = (int) Math.min(len, bytesPerSecond / 16);
        long wait = start + taken * 1_000_000_000L / bytesPerSecond - System.nanoTime();
        if (wait > 0) {
          try {
            Thread.sleep(Duration.ofNanos(wait));
          } catch (InterruptedException e) {
            throw new InterruptedIOException();
          }
        }
      }

      int read = in.read(b, off, len);
      if (read > 0) {
        taken += read;
      }
      return read;
    }

    /**
     * Limits the reads that follow to a number of bytes per second. Zero removes the limit.
     */
    void limit(long bytesPerSecond) {
      this.bytesPerSecond = bytesPerSecond;
      this.start = System.nanoTime();
      this.taken = 0;
    }
  }
}
