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
 * Verifies that prior-knowledge h2c (cleartext HTTP/2 without the Upgrade handshake) is dispatched correctly through
 * {@link org.lattejava.http.server.internal.ProtocolSelector}.
 *
 * @author Daniel DeGroff
 */
public class HTTP2H2cPriorKnowledgeTest extends BaseTest {
  /**
   * Sends a plain HTTP/1.1 request to a listener with h2c prior-knowledge enabled and asserts that the server falls
   * back to HTTP/1.1 and returns a 200 response. This guards against the bug where a non-preface client (e.g. wrk) was
   * sent GOAWAY(PROTOCOL_ERROR) and disconnected instead of being served as HTTP/1.1.
   */
  @Test
  public void h2c_prior_knowledge_h1_fallback() throws Exception {
    HTTPHandler handler = (req, res) -> {
      assertEquals(req.getProtocol(), "HTTP/1.1");
      res.setStatus(200);
      res.getOutputStream().write("hello".getBytes());
      res.getOutputStream().close();
    };

    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    try (var server = makeServer("http", handler, listener).start();
         var sock = new Socket("127.0.0.1", server.getActualPort())) {
      var out = new java.io.PrintWriter(sock.getOutputStream(), false, StandardCharsets.US_ASCII);
      out.print("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n");
      out.flush();

      var in = sock.getInputStream();
      sock.setSoTimeout(5000);
      // Read the entire response and verify it is a valid HTTP/1.1 200 with the expected body.
      var response = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
      assertTrue(response.startsWith("HTTP/1.1 200"), "Expected HTTP/1.1 200 response but got: [" + response.substring(0, Math.min(response.length(), 80)) + "]");
      assertTrue(response.contains("hello"), "Expected body to contain [hello] but got: [" + response + "]");
    }
  }

  /**
   * Sends a raw HTTP/2 connection preface over a plain TCP socket and asserts that the server responds with its own
   * SETTINGS frame, proving that prior-knowledge dispatch works end-to-end.
   */
  @Test
  public void h2c_prior_knowledge_round_trip() throws Exception {
    HTTPHandler handler = (req, res) -> {
      assertEquals(req.getProtocol(), "HTTP/2.0");
      res.setStatus(200);
      res.getOutputStream().write("hello".getBytes());
      res.getOutputStream().close();
    };

    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    try (var server = makeServer("http", handler, listener).start();
         var sock = new Socket("127.0.0.1", server.getActualPort())) {
      var out = sock.getOutputStream();
      // Send connection preface + empty SETTINGS (9 bytes: length=0, type=0x4, flags=0, streamId=0).
      out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes());
      out.write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});
      out.flush();

      var in = sock.getInputStream();
      sock.setSoTimeout(5000);
      byte[] frameHeader = in.readNBytes(9);
      assertEquals(frameHeader.length, 9, "Expected 9-byte frame header from server");
      assertEquals(frameHeader[3], 0x4, "First server frame should be SETTINGS (type 0x4)");
    }
  }

  @Test
  public void h2c_prior_knowledge_refused_when_http2_disabled() throws Exception {
    // Use case: A sniffing cleartext listener with HTTP/2 disabled closes a connection that opens with the HTTP/2
    // preface instead of answering with HTTP/2 SETTINGS.
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0)
        .withSniffProtocolVersion(true)
        .withHTTP2Enabled(false);
    try (var server = makeServer("http", (_, res) -> res.setStatus(200), listener).start();
         var sock = new Socket("127.0.0.1", server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();
      out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes());
      out.write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});
      out.flush();

      // The preface is not a parseable HTTP/1.1 request, so the HTTP/1.1 worker closes without writing anything.
      var received = new ByteArrayOutputStream();
      try {
        sock.getInputStream().transferTo(received);
      } catch (SocketException e) {
        // A reset is also a close with nothing written.
      }
      assertEquals(received.size(), 0, "Expected the connection to close without a response but got [" + received + "]");
    }
  }

  @DataProvider
  public Object[][] sniffing() {
    return new Object[][]{
        // Whether the listener sniffs for the HTTP/2 preface
        {true},
        {false}
    };
  }

  @Test(dataProvider = "sniffing")
  public void empty_line_before_h2_preface_is_answered_as_http1(boolean sniff) throws Exception {
    // Use case: An empty line before the HTTP/2 preface means the connection does not start with the preface, so it is
    // HTTP/1.1 whether or not the listener sniffs. The preface is then a request line with an unsupported version and
    // is answered with 505 before the connection is closed. It counts as an accepted request and not as a bad one.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    AtomicBoolean handlerRan = new AtomicBoolean();
    HTTPHandler handler = (req, res) -> {
      handlerRan.set(true);
      res.setStatus(200);
    };

    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(sniff);
    try (var server = makeServer("http", handler, listener).withInstrumenter(instrumenter).start();
         var sock = new Socket("127.0.0.1", server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();
      out.write("\r\nPRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      out.flush();

      String response = new String(sock.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertEquals(response, "HTTP/1.1 505 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      assertFalse(handlerRan.get(), "The handler must not run for an unsupported version");
      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getBadRequests(), 0);
    }
  }

  @Test
  public void h2_preface_on_non_sniff_cleartext_listener_is_dropped() throws Exception {
    // Use case: The HTTP/2 preface sent to a cleartext listener without protocol sniffing is closed without any
    // response bytes and the handler never runs.
    AtomicBoolean handlerRan = new AtomicBoolean();
    HTTPHandler handler = (req, res) -> {
      handlerRan.set(true);
      res.setStatus(200);
    };

    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0);
    try (var server = makeServer("http", handler, listener).start();
         var sock = new Socket("127.0.0.1", server.getActualPort())) {
      var out = sock.getOutputStream();
      out.write("PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      out.write(new byte[]{0, 0, 0, 0x4, 0, 0, 0, 0, 0});
      out.flush();

      sock.setSoTimeout(5000);
      int total = 0;
      try {
        total = sock.getInputStream().readAllBytes().length;
      } catch (SocketException e) {
        // A reset after the server closed with our bytes unread still proves nothing was served.
      }
      assertEquals(total, 0, "Expected the connection to close without a response");
      assertFalse(handlerRan.get(), "The handler must not run for a protocol mismatch");
    }
  }
}
