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
 * HTTP/1.1 parse-failure handling on a listener that sniffs for the h2c prior-knowledge preface.
 */
public class HTTP1SniffListenerTest extends BaseTest {
  @Test
  public void empty_line_before_first_request_is_served() throws Exception {
    // Use case: On a sniffing listener, an empty line before the first request line is ignored and the request is
    // served as HTTP/1.1 instead of being treated as an unknown protocol and closed without a response.
    var instrumenter = new CountingInstrumenter();
    var observed = new AtomicReference<String>();
    HTTPHandler handler = (req, res) -> {
      observed.set(req.getMethod().name() + "|" + req.getPath() + "|" + req.getProtocol());
      res.setStatus(200);
    };
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var configured = makeServer("http", handler, listener).withInstrumenter(instrumenter).withSendDateHeader(false);
    try (var server = configured.start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write("\r\nGET /path HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();

      // The request is answered and nothing is counted as a bad request or an abnormal close.
      String response = readResponseHead(socket.getInputStream());
      assertEquals(response, "HTTP/1.1 200 \r\nconnection: keep-alive\r\ncontent-length: 0\r\n\r\n");
      assertEquals(observed.get(), "GET|/path|HTTP/1.1");
      assertEquals(instrumenter.getBadRequests(), 0);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test(dataProvider = "unparseable")
  public void parse_failure_after_handled_request_returns_400(String why, String unparseable) throws Exception {
    // Use case: Once a connection on a sniffing listener has served an HTTP/1.1 request, a later unparseable request
    // gets a 400 response before the connection is closed.
    var instrumenter = new CountingInstrumenter();
    HTTPHandler handler = (req, res) -> res.setStatus(200);
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var configured = makeServer("http", handler, listener).withInstrumenter(instrumenter).withSendDateHeader(false);
    try (var server = configured.start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(10_000);
      var in = socket.getInputStream();
      var out = socket.getOutputStream();

      // Serve one valid keep-alive request.
      out.write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
      out.flush();
      assertEquals(readResponseHead(in), "HTTP/1.1 200 \r\nconnection: keep-alive\r\ncontent-length: 0\r\n\r\n");

      // Send an unparseable request on the same connection.
      out.write(unparseable.getBytes(StandardCharsets.US_ASCII));
      out.flush();
      String response = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
      assertEquals(response, "HTTP/1.1 400 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n", why);
      assertEquals(instrumenter.getBadRequests(), 1);
    }
  }

  @Test(dataProvider = "unparseable")
  public void parse_failure_on_first_request_closes_silently(String why, String unparseable) throws Exception {
    // Use case: On a sniffing listener, first bytes that are neither an HTTP/2 preface nor a parseable HTTP/1.1 request
    // close the connection without writing any response or counting a bad request.
    var instrumenter = new CountingInstrumenter();
    var handlerCalled = new AtomicBoolean(false);
    HTTPHandler handler = (req, res) -> {
      handlerCalled.set(true);
      res.setStatus(200);
    };
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    try (var server = makeServer("http", handler, listener).withInstrumenter(instrumenter).start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write(unparseable.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();

      // The server closes with no bytes written.
      assertEquals(socket.getInputStream().readAllBytes().length, 0, why);
      assertFalse(handlerCalled.get());
      assertEquals(instrumenter.getBadRequests(), 0);
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  @DataProvider
  public Object[][] unparseable() {
    String request = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n";
    return new Object[][]{
        // Why the bytes can't be parsed, the bytes
        {"not an HTTP request", "cat /etc/password\r\n\r\n"},
        {"more empty lines than allowed before the request line", "\r\n".repeat(11) + request},
        {"a carriage return without a line feed before the request line", "\r" + request}
    };
  }
}
