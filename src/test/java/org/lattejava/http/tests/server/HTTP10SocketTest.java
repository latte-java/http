/*
 * Copyright (c) 2025, FusionAuth, All Rights Reserved
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific
 * language governing permissions and limitations under the License.
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import static org.testng.Assert.*;

/**
 * Tests the HTTP server by writing directly to the server and reading using sockets to test lower level semantics.
 * <p>
 * Tests here should be focused on testing backwards compatibility with HTTP/1.0
 *
 * @author Daniel DeGroff
 */
public class HTTP10SocketTest extends BaseSocketTest {
  @Test(invocationCount = 100)
  public void keep_alive_defaults() throws Exception {
    // Ensure that the HTTP/1.0 defaults are observed for keep-alive

    // No Connection header, default should be close on the response
    withRequest("""
        GET / HTTP/1.0\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 200 \r
        connection: close\r
        content-length: 0\r
        \r
        """);

    // Ask for close, expect close
    withRequest("""
        GET / HTTP/1.0\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        Connection: close\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 200 \r
        connection: close\r
        content-length: 0\r
        \r
        """);

    // Ask for keep-alive, expect keep-alive
    withRequest("""
        GET / HTTP/1.0\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        Connection: keep-alive\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 200 \r
        connection: keep-alive\r
        content-length: 0\r
        \r
        """);
  }

  /**
   * RFC 9110 §7.6.1: Connection is a comma-separated list of tokens. An HTTP/1.0 client that wants both keep-alive and
   * an upgrade hint will send {@code Connection: keep-alive, upgrade}. The server must honor the {@code keep-alive}
   * token even when other tokens appear alongside it.
   * <p>
   * Use case: HTTP/1.0 client (e.g. some load testers) coupled with a proxy that adds an Upgrade hint. Without
   * token-list parsing the keep-alive request is downgraded to a close, hurting throughput on every iteration.
   */
  @Test
  public void connection_keep_alive_token_among_others_HTTP10() throws Exception {
    withRequest("""
        GET / HTTP/1.0\r
        Host: cyberdyne-systems.com\r
        Connection: keep-alive, upgrade\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 200 \r
        connection: keep-alive\r
        content-length: 0\r
        \r
        """);
  }

  @Test
  public void streamed_response_is_close_delimited() throws Exception {
    // Use case: A response to an HTTP/1.0 client with no Content-Length isn't chunked; the body is sent as-is and the
    // server closes the connection to mark its end, even when the client asked for keep-alive.
    byte[] body = "These pretzels are making me thirsty. ".repeat(1000).getBytes(StandardCharsets.UTF_8);
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.setTrailer("X-Checksum", "abc");
      OutputStream outputStream = res.getOutputStream();
      outputStream.write(body);
      outputStream.close();
    };

    String response = exchange(handler, "GET / HTTP/1.0\r\nHost: cyberdyne-systems.com\r\nConnection: keep-alive\r\n\r\n");
    int bodyStart = response.indexOf("\r\n\r\n") + 4;
    String headers = response.substring(0, bodyStart).toLowerCase(Locale.ROOT);
    assertTrue(headers.startsWith("http/1.1 200 "), response);
    assertTrue(headers.contains("connection: close\r\n"), headers);
    assertFalse(headers.contains("transfer-encoding"), headers);
    assertFalse(headers.contains("content-length"), headers);
    assertEquals(response.substring(bodyStart), new String(body, StandardCharsets.UTF_8));
  }

  @Test
  public void request_with_transfer_encoding_closes_connection() throws Exception {
    // Use case: An HTTP/1.0 request carrying Transfer-Encoding is processed, then the connection is closed even though
    // the client asked for keep-alive.
    var received = new AtomicReference<String>();
    HTTPHandler handler = (req, res) -> {
      received.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
      res.setStatus(200);
    };

    String response = exchange(handler, "POST / HTTP/1.0\r\nHost: cyberdyne-systems.com\r\nConnection: keep-alive\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n");
    assertEquals(response, "HTTP/1.1 200 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
    assertEquals(received.get(), "hello");
  }

  @Test(invocationCount = 100)
  public void test_HTTP_10_OK() throws Exception {
    // Minor version less than the highest supported: HTTP/1.0
    // - While this is an HTTP 1.1 server, RFC 7230 indicates that a message with a higher minor version that is supported
    //   should be accepted and treated as the highest minor version. See section 2.6.
    //
    // Section 2.6
    //
    //          When an HTTP message is received with a major version number that the
    //          recipient implements, but a higher minor version number than what the
    //          recipient implements, the recipient SHOULD process the message as if
    //          it were in the highest minor version within that major version to
    //          which the recipient is conformant.  A recipient can assume that a
    //          message with a higher minor version, when sent to a recipient that
    //          has not yet indicated support for that higher version, is
    //          sufficiently backwards-compatible to be safely processed by any
    //          implementation of the same major version
    withRequest("""
        GET / HTTP/1.0\r
        Host: cyberdyne-systems.com\r
        Connection: close\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 200 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  /**
   * Sends the request and reads the response until the server closes the connection. Fails if the server keeps the
   * connection open.
   */
  private String exchange(HTTPHandler handler, String request) throws Exception {
    try (var ignore = makeServer("http", handler).withSendDateHeader(false).start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(5_000);
      socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      try {
        return new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      } catch (SocketTimeoutException e) {
        fail("The server kept the connection open");
        return null;
      }
    }
  }
}
