/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.server.internal.h2.HTTP2Settings;

import static org.testng.Assert.*;

public class HTTP2SettingsTest extends BaseHTTP2RawTest {
  /** Minimal HPACK GET: {@code :method GET}, {@code :path /}, {@code :scheme http}, {@code :authority localhost}. */
  private static final byte[] MINIMAL_HPACK_GET = {
      (byte) 0x82, (byte) 0x84, (byte) 0x86,
      (byte) 0x41, 0x09, 'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'
  };

  @Test
  public void defaults_match_rfc() {
    HTTP2Settings s = HTTP2Settings.defaults();
    assertEquals(s.headerTableSize(), 4096);
    assertEquals(s.enablePush(), 0);
    assertEquals(s.maxConcurrentStreams(), 100); // Server default = 100 (RFC says unlimited, but conservative default)
    assertEquals(s.initialWindowSize(), 65535);
    assertEquals(s.maxFrameSize(), 16384);
    assertEquals(s.maxHeaderListSize(), Integer.MAX_VALUE);
  }

  @Test
  public void apply_payload_with_two_settings() {
    // SETTINGS_HEADER_TABLE_SIZE (1) = 8192; SETTINGS_INITIAL_WINDOW_SIZE (4) = 1048576
    byte[] payload = {
        0, 1, 0, 0, 0x20, 0,          // id=1, value=8192
        0, 4, 0, 0x10, 0, 0           // id=4, value=1048576
    };
    HTTP2Settings s = HTTP2Settings.defaults();
    s.applyPayload(payload);
    assertEquals(s.headerTableSize(), 8192);
    assertEquals(s.initialWindowSize(), 1048576);
  }

  @Test
  public void apply_payload_unknown_id_ignored() {
    byte[] payload = {0, 99, 0, 0, 0, 0}; // unknown setting id 99
    HTTP2Settings s = HTTP2Settings.defaults();
    s.applyPayload(payload); // should not throw
  }

  @Test
  public void apply_payload_invalid_initial_window_size() {
    // INITIAL_WINDOW_SIZE > 2^31 - 1 → FLOW_CONTROL_ERROR per RFC §6.5.2
    byte[] payload = {0, 4, (byte) 0x80, 0, 0, 0}; // value = 2^31
    HTTP2Settings s = HTTP2Settings.defaults();
    expectThrows(HTTP2Settings.HTTP2SettingsException.class, () -> s.applyPayload(payload));
  }

  @Test
  public void to_payload_emits_exact_bytes() {
    // The server advertises exactly six settings (36 bytes), big-endian: 2-byte id, 4-byte value.
    byte[] expected = {
        0, 1, 0, 0, 0x10, 0,                               // HEADER_TABLE_SIZE = 4096
        0, 2, 0, 0, 0, 0,                                  // ENABLE_PUSH = 0 (server never pushes)
        0, 3, 0, 0, 0, 0x64,                               // MAX_CONCURRENT_STREAMS = 100
        0, 4, 0, 0, (byte) 0xFF, (byte) 0xFF,              // INITIAL_WINDOW_SIZE = 65535
        0, 5, 0, 0, 0x40, 0,                               // MAX_FRAME_SIZE = 16384
        0, 6, 0x7F, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF  // MAX_HEADER_LIST_SIZE = 2^31-1
    };
    assertEquals(HTTP2Settings.defaults().toPayload(), expected);
  }

  @Test
  public void to_payload_round_trips_through_apply_payload() {
    HTTP2Settings original = HTTP2Settings.defaults()
        .withHeaderTableSize(8192)
        .withMaxConcurrentStreams(250)
        .withInitialWindowSize(1048576)
        .withMaxFrameSize(32768)
        .withMaxHeaderListSize(16384);

    HTTP2Settings parsed = HTTP2Settings.defaults();
    parsed.applyPayload(original.toPayload());

    assertEquals(parsed.headerTableSize(), 8192);
    assertEquals(parsed.maxConcurrentStreams(), 250);
    assertEquals(parsed.initialWindowSize(), 1048576);
    assertEquals(parsed.maxFrameSize(), 32768);
    assertEquals(parsed.maxHeaderListSize(), 16384);
    assertEquals(parsed.enablePush(), 0); // server never pushes
  }

  @DataProvider
  public Object[][] settingsAtMaximum() {
    return new Object[][]{
        {"HEADER_TABLE_SIZE", 0x1, Integer.MAX_VALUE},
        {"MAX_CONCURRENT_STREAMS", 0x3, Integer.MAX_VALUE},
        {"MAX_FRAME_SIZE", 0x5, 16_777_215},
        {"MAX_HEADER_LIST_SIZE", 0x6, Integer.MAX_VALUE}
    };
  }

  @Test(dataProvider = "settingsAtMaximum")
  public void mid_connection_setting_at_maximum_is_acknowledged(String name, int id, int value) throws Exception {
    // Use case: A mid-connection SETTINGS carrying a parameter at its largest legal value is acknowledged and the
    // connection keeps serving.
    try (var server = makeServer("http", (req, res) -> res.setStatus(200), sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      writeSetting(sock.getOutputStream(), id, value);
      awaitFrame(sock.getInputStream(), 0x4, 0x1 /* ACK */);
      assertPingAcked(sock);
    }
  }

  @DataProvider
  public Object[][] settingsAboveMaximum() {
    return new Object[][]{
        {"HEADER_TABLE_SIZE", 0x1, 0x8000_0000},
        {"MAX_CONCURRENT_STREAMS", 0x3, 0x8000_0000},
        {"MAX_FRAME_SIZE", 0x5, 16_777_216},
        {"MAX_HEADER_LIST_SIZE", 0x6, 0x8000_0000}
    };
  }

  @Test(dataProvider = "settingsAboveMaximum")
  public void mid_connection_setting_above_maximum_triggers_protocol_error(String name, int id, int value)
      throws Exception {
    // Use case: A mid-connection SETTINGS carrying a parameter one past its largest legal value is a connection
    // PROTOCOL_ERROR.
    try (var server = makeServer("http", (req, res) -> res.setStatus(200), sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      writeSetting(sock.getOutputStream(), id, value);
      int code = readGoaway(sock.getInputStream())[1];
      assertEquals(code, 0x1, "Expected GOAWAY(PROTOCOL_ERROR=0x1) for " + name + "; got: " + code);
    }
  }

  @Test
  public void initial_window_size_decrease_shrinks_open_stream_send_window() throws Exception {
    // Use case: Lowering INITIAL_WINDOW_SIZE mid-connection shrinks the send window of an already-open stream, so the
    // response stalls at the new window until the client grants more credit.
    int smallWindow = 10;
    int bodyLength = 100;
    CountDownLatch release = new CountDownLatch(1);
    HTTPHandler handler = (req, res) -> {
      try {
        release.await(10, TimeUnit.SECONDS);
      } catch (InterruptedException ignore) {
      }
      res.setStatus(200);
      res.getOutputStream().write(new byte[bodyLength]);
      res.getOutputStream().close();
    };
    try (var server = makeServer("http", handler, sniffListener()).withCompressByDefault(false).start();
         var sock = openH2CConnection(server.getActualPort())) {
      var out = sock.getOutputStream();
      var in = sock.getInputStream();
      sock.setSoTimeout(5000);
      // Open stream 1; its handler waits before writing.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1, 0x4 | 0x1 /* END_HEADERS|END_STREAM */, 1);
      out.write(MINIMAL_HPACK_GET);
      out.flush();

      // Shrink the initial window while the stream is open and wait for the ACK.
      writeSetting(out, 0x4 /* INITIAL_WINDOW_SIZE */, smallWindow);
      awaitFrame(in, 0x4, 0x1 /* ACK */);

      // Let the handler write; only the shrunken window's worth of DATA may arrive.
      release.countDown();
      int received = 0;
      while (received < smallWindow) {
        received += awaitFrame(in, 0x0 /* DATA */, 0).length;
      }
      assertEquals(received, smallWindow, "DATA beyond the shrunken stream window was sent");
      sock.setSoTimeout(500);
      expectThrows(SocketTimeoutException.class, () -> readFrameHeader(in));

      // Granting the rest of the body's credit lets the response finish.
      sock.setSoTimeout(5000);
      writeFrameHeader(out, 4, 0x8 /* WINDOW_UPDATE */, 0, 1);
      out.write(new byte[]{0, 0, 0, (byte) (bodyLength - smallWindow)});
      out.flush();
      while (true) {
        int[] header = readFrameHeader(in);
        assertEquals(in.readNBytes(header[3]).length, header[3]);
        if (header[0] == 0x0) {
          received += header[3];
          if ((header[1] & 0x1) != 0) {
            break;
          }
        }
      }
      assertEquals(received, bodyLength);
    }
  }

  private static HTTPListenerConfiguration sniffListener() {
    return new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
  }

  /** Writes a SETTINGS frame with a single parameter. */
  private void writeSetting(OutputStream out, int id, int value) throws Exception {
    writeFrameHeader(out, 6, 0x4 /* SETTINGS */, 0, 0);
    out.write(new byte[]{(byte) (id >> 8), (byte) id, (byte) (value >> 24), (byte) (value >> 16), (byte) (value >> 8), (byte) value});
    out.flush();
  }
}
