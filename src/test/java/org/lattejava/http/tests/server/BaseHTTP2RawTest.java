/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;

import org.lattejava.http.server.internal.h2.*;

import static org.testng.Assert.*;

/**
 * Base class for raw-frame HTTP/2 tests: opens h2c prior-knowledge connections and reads/writes frames at the byte
 * level. Hoisted from per-class copies so protocol changes (e.g. the handshake-flight composition) are edited once.
 */
public abstract class BaseHTTP2RawTest extends BaseTest {
  /** Minimal HPACK GET: {@code :method GET}, {@code :path /}, {@code :scheme http}, {@code :authority localhost}. */
  protected static final byte[] MINIMAL_HPACK_GET = {
      (byte) 0x82,                          // :method: GET
      (byte) 0x84,                          // :path: /
      (byte) 0x86,                          // :scheme: http
      // :authority: localhost (literal with indexing, name from static table index 1)
      (byte) 0x41, 0x09,
      'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'
  };

  /**
   * Builds the HPACK header block of a request for {@code /} with the given method and extra headers (name and value
   * pairs). The block refers to nothing in the dynamic table, so it can be sent on any stream of a connection.
   */
  protected static byte[] requestBlock(String method, String... headers) {
    List<HPACKDynamicTable.HeaderField> fields = new ArrayList<>();
    fields.add(new HPACKDynamicTable.HeaderField(":method", method));
    fields.add(new HPACKDynamicTable.HeaderField(":path", "/"));
    fields.add(new HPACKDynamicTable.HeaderField(":scheme", "http"));
    fields.add(new HPACKDynamicTable.HeaderField(":authority", "localhost"));
    for (int i = 0; i < headers.length; i += 2) {
      fields.add(new HPACKDynamicTable.HeaderField(headers[i], headers[i + 1]));
    }
    return new HPACKEncoder(new HPACKDynamicTable(4096)).encode(fields);
  }

  /** A cleartext loopback listener on an OS-assigned port that sniffs for the h2c prior-knowledge preface. */
  protected static HTTPListenerConfiguration sniffListener() {
    return new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
  }

  /**
   * Waits until {@code thread} is parked in a wait, so that a test wakes a thread that is really waiting instead of one
   * that has not reached the wait yet. Fails if the thread ends or never parks.
   */
  protected static void awaitParked(Thread thread) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (true) {
      Thread.State state = thread.getState();
      if (state == Thread.State.WAITING || state == Thread.State.TIMED_WAITING) {
        return;
      }
      assertNotEquals(state, Thread.State.TERMINATED, "The thread ended without parking");
      assertTrue(System.nanoTime() < deadline, "The thread never parked, its state is [" + state + "]");
      Thread.sleep(1);
    }
  }

  /**
   * Waits until a handler that writes without pause has stopped making progress and its thread is parked, which is the
   * handler waiting on a full writer queue because the client isn't reading.
   */
  protected static void awaitStalled(AtomicReference<Thread> handlerThread, AtomicLong written)
      throws InterruptedException {
    awaitStalled(() -> handlerThread.get().getState() == Thread.State.WAITING, written);
  }

  /**
   * Waits until handlers that write without pause have stopped making progress and {@code parked} reports that their
   * threads are parked, which is the handlers waiting on a full writer queue because the client isn't reading.
   */
  protected static void awaitStalled(BooleanSupplier parked, AtomicLong written) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    long last = -1;
    while (true) {
      assertTrue(System.nanoTime() < deadline, "The handlers never stalled, they wrote [" + written.get() + "] bytes");
      long current = written.get();
      if (current > 0 && current == last && parked.getAsBoolean()) {
        return;
      }
      last = current;
      Thread.sleep(500);
    }
  }

  /**
   * Waits until {@code thread} is in {@code expected}, for a test that depends on which kind of wait a thread is in: a
   * wait with a time limit, one without, or a wait for a monitor. Fails if the thread ends or never gets there.
   */
  protected static void awaitState(Thread thread, Thread.State expected) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (true) {
      Thread.State state = thread.getState();
      if (state == expected) {
        return;
      }
      assertNotEquals(state, Thread.State.TERMINATED, "The thread ended before its state was [" + expected + "]");
      assertTrue(System.nanoTime() < deadline,
          "The thread's state is [" + state + "] and never was [" + expected + "]");
      Thread.sleep(1);
    }
  }

  /**
   * Builds an HPACK fragment that is small on the wire and large once decoded: one long literal added to the dynamic
   * table followed by many one-byte references to it. Append it to a header block to push the decoded header list past
   * the server's limit while the block itself stays under it.
   */
  protected static byte[] headerListBomb() {
    var block = new ByteArrayOutputStream();
    block.write(0x40); // literal with incremental indexing, new name
    block.write(6);
    block.writeBytes("x-bomb".getBytes(StandardCharsets.US_ASCII));
    byte[] value = "a".repeat(4000).getBytes(StandardCharsets.US_ASCII);
    block.write(0x7F); // 7-bit prefixed length that continues
    int remaining = value.length - 127;
    while (remaining >= 128) {
      block.write((remaining & 0x7F) | 0x80);
      remaining >>>= 7;
    }
    block.write(remaining);
    block.writeBytes(value);
    for (int i = 0; i < 100; i++) {
      block.write(0xBE); // the newest dynamic table entry
    }
    return block.toByteArray();
  }

  /** Decodes the error code from a GOAWAY payload. */
  protected static int goawayErrorCode(byte[] payload) {
    assertTrue(payload.length >= 8, "GOAWAY payload too short [" + payload.length + "]");
    return ((payload[4] & 0xFF) << 24) | ((payload[5] & 0xFF) << 16) | ((payload[6] & 0xFF) << 8) | (payload[7] & 0xFF);
  }

  /**
   * Open an h2c prior-knowledge connection and return the socket after the handshake is complete (server SETTINGS and
   * SETTINGS ACK have been drained, and the server's SETTINGS acknowledged).
   */
  protected Socket openH2CConnection(int port) throws Exception {
    return completeHTTP2Handshake(new Socket("127.0.0.1", port));
  }

  /**
   * Open an h2c prior-knowledge connection whose receive buffer is fixed before it connects, so a client that reads
   * slowly holds the response back in the server's socket buffers, and complete the handshake as
   * {@link #openH2CConnection(int)} does.
   */
  protected Socket openH2CConnection(int port, int receiveBufferSize) throws Exception {
    // Sized before connecting. A buffer the transport sizes on its own can grow and take in the whole response.
    var sock = new Socket();
    sock.setReceiveBufferSize(receiveBufferSize);
    sock.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port));
    return completeHTTP2Handshake(sock);
  }

  /**
   * Open a TLS connection that negotiates {@code h2} through ALPN and return the socket after the HTTP/2 handshake is
   * complete (server SETTINGS and SETTINGS ACK have been drained, and the server's SETTINGS acknowledged).
   */
  protected SSLSocket openH2TLSConnection(int port) throws Exception {
    var sslContext = SecurityTools.clientContext(rootCertificate);
    var sock = (SSLSocket) sslContext.getSocketFactory().createSocket("127.0.0.1", port);
    var params = sock.getSSLParameters();
    params.setApplicationProtocols(new String[]{"h2"});
    sock.setSSLParameters(params);
    sock.startHandshake();
    assertEquals(sock.getApplicationProtocol(), "h2");
    return (SSLSocket) completeHTTP2Handshake(sock);
  }

  /**
   * Opens an h2c connection for a client that never reads. Its send windows are as large as they go, so only the
   * transport limits a response, and its receive buffer is small and fixed, so a response the transport has stopped
   * stays stopped. The server's handshake frames are left unread.
   */
  protected Socket openUnreadConnection(int port) throws Exception {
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

  /**
   * Sends a PING and drains inbound frames until its ACK arrives. Fails on a GOAWAY or EOF first, so a passing call
   * proves the server is still serving the connection.
   */
  protected void assertPingAcked(Socket sock) throws Exception {
    var out = sock.getOutputStream();
    writeFrameHeader(out, 8, 0x6 /* PING */, 0, 0);
    out.write(new byte[8]);
    out.flush();
    awaitFrame(sock.getInputStream(), 0x6, 0x1);
  }

  /**
   * Drains inbound frames until one of {@code type} with every bit of {@code flagMask} set arrives, and returns its
   * payload. Fails if a GOAWAY arrives first (unless GOAWAY is the awaited type) or the connection closes.
   */
  protected byte[] awaitFrame(InputStream in, int type, int flagMask) throws Exception {
    while (true) {
      int[] header = readFrameHeader(in);
      byte[] payload = in.readNBytes(header[3]);
      assertEquals(payload.length, header[3], "EOF while reading a frame payload");
      if (header[0] == type && (header[1] & flagMask) == flagMask) {
        return payload;
      }
      if (header[0] == 0x7) {
        fail("Expected frame type [" + type + "] but got GOAWAY with error code [" + goawayErrorCode(payload) + "]");
      }
    }
  }

  /**
   * Drains inbound frames until GOAWAY arrives and returns {lastStreamId, errorCode}. Fails if the connection closes
   * first.
   */
  protected int[] readGoaway(InputStream in) throws Exception {
    byte[] payload = awaitFrame(in, 0x7, 0);
    int code = goawayErrorCode(payload);
    int lastStreamId = ((payload[0] & 0x7F) << 24) | ((payload[1] & 0xFF) << 16) | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
    return new int[]{lastStreamId, code};
  }

  /** Reads one 9-byte frame header; returns {type, flags, streamId, length}. */
  protected int[] readFrameHeader(InputStream in) throws Exception {
    byte[] h = in.readNBytes(9);
    assertEquals(h.length, 9, "EOF while reading a frame header");
    int length = ((h[0] & 0xFF) << 16) | ((h[1] & 0xFF) << 8) | (h[2] & 0xFF);
    return new int[]{h[3] & 0xFF, h[4] & 0xFF,
        ((h[5] & 0x7F) << 24) | ((h[6] & 0xFF) << 16) | ((h[7] & 0xFF) << 8) | (h[8] & 0xFF), length};
  }

  /**
   * Drain inbound frames until GOAWAY (type {@code 0x7}) arrives or the connection closes. Returns the GOAWAY error
   * code, or {@code -1} if EOF arrived first.
   */
  protected int readUntilGoaway(InputStream in) throws Exception {
    while (true) {
      int b0 = in.read();
      if (b0 == -1) {
        return -1;
      }
      byte[] rest = new byte[8];
      int read = in.readNBytes(rest, 0, 8);
      if (read != 8) {
        return -1;
      }
      int length = ((b0 & 0xFF) << 16) | ((rest[0] & 0xFF) << 8) | (rest[1] & 0xFF);
      int type = rest[2] & 0xFF;
      byte[] payload = in.readNBytes(length);
      if (type == 0x7) {  // GOAWAY
        if (payload.length < 8) {
          return -1;
        }
        return ((payload[4] & 0xFF) << 24) | ((payload[5] & 0xFF) << 16) | ((payload[6] & 0xFF) << 8) | (payload[7] & 0xFF);
      }
    }
  }

  /**
   * Reads and discards frames until a response HEADERS frame (type {@code 0x1}) arrives. Returns the <b>stream ID</b>
   * of that frame — NOT an HTTP status; decoding the status would require HPACK. Returns {@code -1} on EOF.
   */
  protected int readUntilResponseHeaders(InputStream in) throws Exception {
    while (true) {
      int b0 = in.read();
      if (b0 == -1) {
        return -1;
      }
      byte[] rest = new byte[8];
      int read = in.readNBytes(rest, 0, 8);
      if (read != 8) {
        return -1;
      }
      int length = ((b0 & 0xFF) << 16) | ((rest[0] & 0xFF) << 8) | (rest[1] & 0xFF);
      int type = rest[2] & 0xFF;
      int streamId = ((rest[4] & 0x7F) << 24) | ((rest[5] & 0xFF) << 16) | ((rest[6] & 0xFF) << 8) | (rest[7] & 0xFF);
      in.readNBytes(length);
      if (type == 0x1) {  // HEADERS
        return streamId;
      }
    }
  }

  /**
   * Drain inbound frames until RST_STREAM (type {@code 0x3}) arrives or the connection closes. Returns the RST_STREAM
   * error code, or {@code -1} if EOF or GOAWAY arrived first.
   */
  protected int readUntilRstStream(InputStream in) throws Exception {
    while (true) {
      int b0 = in.read();
      if (b0 == -1) {
        return -1;
      }
      byte[] rest = new byte[8];
      int read = in.readNBytes(rest, 0, 8);
      if (read != 8) {
        return -1;
      }
      int length = ((b0 & 0xFF) << 16) | ((rest[0] & 0xFF) << 8) | (rest[1] & 0xFF);
      int type = rest[2] & 0xFF;
      byte[] payload = in.readNBytes(length);
      if (type == 0x3) { // RST_STREAM
        if (payload.length < 4) {
          return -1;
        }
        return ((payload[0] & 0xFF) << 24) | ((payload[1] & 0xFF) << 16) | ((payload[2] & 0xFF) << 8) | (payload[3] & 0xFF);
      }
      if (type == 0x7) { // GOAWAY — connection error instead
        return -1;
      }
    }
  }

  /**
   * Writes one whole frame: its header and payload.
   */
  protected void writeFrame(OutputStream out, int type, int flags, int streamId, byte[] payload) throws Exception {
    writeFrameHeader(out, payload.length, type, flags, streamId);
    out.write(payload);
  }

  /**
   * Write a 9-byte frame header.
   */
  protected void writeFrameHeader(OutputStream out, int length, int type, int flags, int streamId) throws Exception {
    out.write(new byte[]{
        (byte) ((length >> 16) & 0xFF), (byte) ((length >> 8) & 0xFF), (byte) (length & 0xFF),
        (byte) type, (byte) flags,
        (byte) ((streamId >> 24) & 0x7F), (byte) ((streamId >> 16) & 0xFF),
        (byte) ((streamId >> 8) & 0xFF), (byte) (streamId & 0xFF)
    });
  }

  /**
   * Sends the client connection preface and an empty SETTINGS frame on {@code sock}, drains the server's handshake
   * flight and returns {@code sock}.
   */
  private Socket completeHTTP2Handshake(Socket sock) throws Exception {
    var out = sock.getOutputStream();
    out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes());
    out.write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});  // empty SETTINGS
    out.flush();

    var in = sock.getInputStream();
    // Drain the server's handshake flight by frame type until the SETTINGS ACK: server SETTINGS, an optional
    // stream-0 WINDOW_UPDATE (the connection-window advertisement rides the first flight), then the ACK of our
    // SETTINGS. Type-driven rather than positional so the drain is independent of the advertisement's presence.
    while (true) {
      byte[] header = in.readNBytes(9);
      if (header.length < 9) {
        throw new EOFException("Connection closed during the h2c handshake");
      }
      int length = ((header[0] & 0xFF) << 16) | ((header[1] & 0xFF) << 8) | (header[2] & 0xFF);
      in.readNBytes(length);
      if ((header[3] & 0xFF) == 0x4 && (header[4] & 0x1) != 0) {
        return sock; // SETTINGS ACK — handshake complete.
      }
      if ((header[3] & 0xFF) == 0x4) {
        // RFC 9113 §6.5.3 — acknowledge the server's SETTINGS, as every client does. The server applies its stream
        // window to the streams that follow once it has this.
        out.write(new byte[]{0, 0, 0, 0x4, 0x1, 0, 0, 0, 0});
        out.flush();
      }
    }
  }
}
