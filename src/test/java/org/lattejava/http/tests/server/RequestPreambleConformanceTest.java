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
 * Raw-socket conformance tests for {@code RequestPreambleState}. Covers items that 2026-04-27-HTTP1.1.md §6 lists as ⚠️ "needs
 * test" — the parser already rejects these per the security audit (Vuln 3 et al.); this file locks that behavior in.
 *
 * @author Daniel DeGroff
 */
public class RequestPreambleConformanceTest extends BaseSocketTest {
  @Test
  public void bare_cr_in_header_value_rejected() throws Exception {
    // RFC 9112 §5: bare CR (CR not followed by LF) inside a header value MUST be rejected. The field-value state only accepts \r as a transition to FieldCR, and FieldCR only accepts \n.
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        X: bad\rmore\r
        Content-Length: 0\r
        \r
        """
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test
  public void chunk_extensions_parsed_and_discarded() throws Exception {
    // RFC 9112 §7.1.1: chunk-ext is allowed and ignored. Verifies a request with chunk-ext succeeds.
    withRequest("""
        POST /echo HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Transfer-Encoding: chunked\r
        \r
        5;name=value\r
        hello\r
        0\r
        \r
        """
    ).expectResponseSubstring("HTTP/1.1 200 ");
  }

  @Test
  public void method_is_case_sensitive() throws Exception {
    // Use case: The method token reaches the handler exactly as sent, so a lowercase method isn't treated as the
    // standard uppercase method.
    // Spec: RFC 9110 §9.1.
    var method = new AtomicReference<HTTPMethod>();
    withRequest("""
        get / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Length: 0\r
        \r
        """
    ).withHandler((req, res) -> {
      method.set(req.getMethod());
      res.setStatus(200);
    }).expectResponseSubstring("HTTP/1.1 200 ");
    assertEquals(method.get().name(), "get");
    assertFalse(method.get().is(HTTPMethod.GET));

    // Standard names still resolve to the shared constants.
    assertSame(HTTPMethod.of("GET"), HTTPMethod.GET);
  }

  @DataProvider
  public Object[][] emptyLineAfterBody() {
    String contentLength = "POST /first HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nContent-Length: 5\r\n\r\nhello";
    String chunked = "POST /first HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nTransfer-Encoding: chunked\r\n\r\n"
        + "5\r\nhello\r\n0\r\n\r\n";
    String second = "GET /second HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n";
    return new Object[][]{
        // How the bytes reach the server, the writes in order
        {"everything in one write", List.of(contentLength + "\r\n" + second)},
        {"the empty line arrives with the body", List.of(contentLength + "\r\n", second)},
        {"the empty line arrives with the next request", List.of(contentLength, "\r\n" + second)},
        {"the empty line arrives on its own", List.of(contentLength, "\r\n", second)},
        {"the empty line follows a chunked body", List.of(chunked + "\r\n" + second)}
    };
  }

  @Test(dataProvider = "emptyLineAfterBody")
  public void empty_line_after_request_body_skipped(String delivery, List<String> writes) throws Exception {
    // Use case: An empty line a client sends after a request body is ignored, so the next request on the same
    // connection is served instead of being rejected.
    // Spec: RFC 9112 §2.2.
    var instrumenter = new CountingInstrumenter();
    var observed = new CopyOnWriteArrayList<String>();
    HTTPHandler handler = (req, res) -> {
      String body = new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      observed.add(req.getMethod().name() + "|" + req.getPath() + "|" + body);
      res.setStatus(200);
    };

    try (var ignored = makeServer("http", handler, instrumenter).withSendDateHeader(false).start();
         var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      var in = socket.getInputStream();
      var out = socket.getOutputStream();

      // Send the writes one at a time, leaving the server time to read each one before the next arrives.
      for (String write : writes) {
        out.write(write.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        sleep(100);
      }

      // Both requests are served on the same connection.
      String expected = "HTTP/1.1 200 \r\nconnection: keep-alive\r\ncontent-length: 0\r\n\r\n";
      assertEquals(readResponseHead(in), expected, "First response when " + delivery + ".");
      assertEquals(readResponseHead(in), expected, "Second response when " + delivery + ".");
      assertEquals(observed, List.of("POST|/first|hello", "GET|/second|"));
      assertEquals(instrumenter.getAcceptedRequests(), 2);
      assertEquals(instrumenter.getBadRequests(), 0);
    }
  }

  @Test
  public void empty_line_after_request_body_then_close_is_not_a_bad_request() throws Exception {
    // Use case: A client that sends an empty line after a request body and then closes gets its one response and
    // nothing else, and the empty line is not counted as a bad request.
    // Spec: RFC 9112 §2.2.
    var instrumenter = new CountingInstrumenter();
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      res.setStatus(200);
    };

    try (var ignored = makeServer("http", handler, instrumenter).withSendDateHeader(false).start();
         var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      var in = socket.getInputStream();
      var out = socket.getOutputStream();

      // Send a request whose body is followed by an empty line and read its response.
      String request = "POST / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nContent-Length: 5\r\n\r\nhello\r\n";
      out.write(request.getBytes(StandardCharsets.US_ASCII));
      out.flush();
      assertEquals(readResponseHead(in), "HTTP/1.1 200 \r\nconnection: keep-alive\r\ncontent-length: 0\r\n\r\n");

      // Close the client's side. The server closes without writing anything more.
      socket.shutdownOutput();
      assertEquals(new String(in.readAllBytes(), StandardCharsets.US_ASCII), "");
      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getBadRequests(), 0);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test
  public void empty_line_before_request_line_skipped() throws Exception {
    // Use case: An empty line before the request line of the first request on a connection is ignored, so the request
    // reaches the handler and the connection stays open.
    // Spec: RFC 9112 §2.2.
    var observed = new AtomicReference<String>();
    withRequest("""
        \r
        GET /path HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """
    ).withHandler((req, res) -> {
      observed.set(req.getMethod().name() + "|" + req.getPath() + "|" + req.getProtocol());
      res.setStatus(200);
    }).expectResponse("""
        HTTP/1.1 200 \r
        connection: keep-alive\r
        content-length: 0\r
        \r
        """);
    assertEquals(observed.get(), "GET|/path|HTTP/1.1");
  }

  @Test
  public void empty_method_rejected() throws Exception {
    // Use case: A request line that starts with a space has no method, so it is rejected with 400 before the handler
    // runs.
    var handlerCalled = new AtomicBoolean(false);
    withRequest("""
         / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Length: 0\r
        \r
        """
    ).withHandler((_, res) -> {
      handlerCalled.set(true);
      res.setStatus(200);
    }).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
    assertFalse(handlerCalled.get());
  }

  @Test
  public void header_value_surrounding_ows_stripped() throws Exception {
    // RFC 9112 §5: field-line = field-name ":" OWS field-value OWS — the surrounding OWS is not part of the value. The handler-side
    // assertions prove stored values arrive with edge SP/HTAB stripped (internal whitespace kept), including the Transfer-Encoding
    // value, whose trailing space previously left the body unread and desynced the keep-alive socket.
    withRequest("""
        POST / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        X-Padded: \ta  b \t\r
        Transfer-Encoding: chunked \r
        \r
        0\r
        \r
        """
    ).withHandler((req, res) -> {
      req.getInputStream().readAllBytes();
      boolean trimmed = "a  b".equals(req.getHeader("X-Padded")) && "chunked".equals(req.getTransferEncoding());
      res.setStatus(trimmed ? 200 : 500);
    }).expectResponse("""
        HTTP/1.1 200 \r
        connection: keep-alive\r
        content-length: 0\r
        \r
        """);
  }

  @Test
  public void empty_host_value_rejected() throws Exception {
    // RFC 9112 §3.2.3 is silent on empty Host, but common practice is to reject as 400. Lock current behavior in;
    // if this fails, Task 5 adds the validation and re-enables this test.
    withRequest("""
        GET / HTTP/1.1\r
        Host: \r
        Content-Length: 0\r
        \r
        """
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test
  public void obs_fold_rejected() throws Exception {
    // RFC 9112 §5.2: obs-fold (line continuation via leading SP/HTAB) is forbidden. The Start state of HTTPFieldParser only accepts CR (empty block) or a token character (new field name) — a leading SP or HTAB is rejected.
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        X-Folded: line1\r
         line2\r
        Content-Length: 0\r
        \r
        """
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test
  public void options_asterisk_form_accepted() throws Exception {
    // RFC 9110 §9.3.7: OPTIONS * is the asterisk-form for server-wide capability queries.
    withRequest("""
        OPTIONS * HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """
    ).expectResponseSubstring("HTTP/1.1 200 ");
  }

  @Test
  public void repeated_spaces_in_request_line_accepted() throws Exception {
    // Use case: Runs of spaces between the request-line components are treated as one separator, and the handler sees
    // the path and protocol without the extra spaces.
    var observed = new AtomicReference<String>();
    withRequest("""
        GET   /path   HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """
    ).withHandler((req, res) -> {
      observed.set(req.getMethod().name() + "|" + req.getPath() + "|" + req.getProtocol());
      res.setStatus(200);
    }).expectResponse("""
        HTTP/1.1 200 \r
        connection: keep-alive\r
        content-length: 0\r
        \r
        """);
    assertEquals(observed.get(), "GET|/path|HTTP/1.1");
  }

  @Test
  public void whitespace_before_colon_rejected() throws Exception {
    // RFC 9112 §5.1: no whitespace allowed between the field-name and the colon. HeaderName accepts only token chars or ':'.
    withRequest("""
        GET / HTTP/1.1\r
        Host : cyberdyne-systems.com\r
        Content-Length: 0\r
        \r
        """
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }
}
