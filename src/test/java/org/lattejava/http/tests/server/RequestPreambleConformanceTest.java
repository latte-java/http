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
  public Object[][] emptyLineAfterRequest() {
    String contentLength = "POST /first HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nContent-Length: 5\r\n\r\nhello";
    String chunked = "POST /first HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nTransfer-Encoding: chunked\r\n\r\n"
        + "5\r\nhello\r\n0\r\n\r\n";
    String bodyless = "POST /first HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n";
    String second = "GET /second HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n";
    String maximum = "\r\n".repeat(10);
    return new Object[][]{
        // How the bytes reach the server, the writes in order, the body of the first request
        {"everything in one write", List.of(contentLength + "\r\n" + second), "hello"},
        {"the empty line arrives with the body", List.of(contentLength + "\r\n", second), "hello"},
        {"the empty line arrives with the next request", List.of(contentLength, "\r\n" + second), "hello"},
        {"the empty line arrives on its own", List.of(contentLength, "\r\n", second), "hello"},
        {"the empty line is split across two writes", List.of(contentLength + "\r", "\n" + second), "hello"},
        {"the empty line follows a chunked body", List.of(chunked + "\r\n" + second), "hello"},
        {"the empty line follows a request without a body", List.of(bodyless + "\r\n" + second), ""},
        {"each request follows the most empty lines allowed", List.of(maximum + contentLength + maximum + second), "hello"}
    };
  }

  @Test(dataProvider = "emptyLineAfterRequest")
  public void empty_line_after_request_skipped(String delivery, List<String> writes, String firstBody) throws Exception {
    // Use case: Empty lines a client sends after a request are ignored, so the next request on the same connection is
    // served instead of being rejected. The limit on empty lines applies to each request separately.
    // Spec: RFC 9112 §2.2.
    var instrumenter = new ThreadSafeCountingInstrumenter();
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

      // Send the writes one at a time, leaving the server time to read each one before the next arrives.
      sendWrites(socket, writes);

      // Both requests are served on the same connection.
      String expected = "HTTP/1.1 200 \r\nconnection: keep-alive\r\ncontent-length: 0\r\n\r\n";
      assertEquals(readResponseHead(in), expected, "First response when " + delivery + ".");
      assertEquals(readResponseHead(in), expected, "Second response when " + delivery + ".");
      assertEquals(observed, List.of("POST|/first|" + firstBody, "GET|/second|"));
      assertEquals(instrumenter.getAcceptedRequests(), 2);
      assertEquals(instrumenter.getBadRequests(), 0);
    }
  }

  @Test
  public void empty_line_after_request_body_then_close_is_not_a_bad_request() throws Exception {
    // Use case: A client that sends an empty line after a request body and then closes gets its one response and
    // nothing else, and the empty line is not counted as a bad request.
    // Spec: RFC 9112 §2.2.
    var instrumenter = new ThreadSafeCountingInstrumenter();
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

  @DataProvider
  public Object[][] emptyLineHeaderSize() {
    return new Object[][]{
        // Maximum header size relative to the empty line plus the preamble, expected response
        {0, "HTTP/1.1 200 \r\nconnection: keep-alive\r\ncontent-length: 0\r\n\r\n"},
        {-1, "HTTP/1.1 431 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n"}
    };
  }

  @Test(dataProvider = "emptyLineHeaderSize")
  public void empty_line_counts_toward_max_header_size(int maximumRelativeToRequest, String expectedResponse)
      throws Exception {
    // Use case: The bytes of a skipped empty line count toward the maximum header size, so a request is served when
    // the limit covers the empty line and its preamble and is rejected with 431 when the limit is one byte smaller.
    String request = "\r\nGET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n";
    int length = request.getBytes(StandardCharsets.UTF_8).length;

    withRequest(request)
        .withMaxRequestHeaderSize(length + maximumRelativeToRequest)
        .expectResponse(expectedResponse);
  }

  @DataProvider
  public Object[][] emptyLineThenClose() {
    return new Object[][]{
        // What the client sends before it closes
        {"\r\n"},
        {"\r"}
    };
  }

  @Test(dataProvider = "emptyLineThenClose")
  public void empty_line_then_close_before_first_request(String sent) throws Exception {
    // Use case: A client that sends all or part of an empty line and then closes without sending a request gets no
    // response, and the connection is not counted as a bad request or an abnormal close.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    HTTPHandler handler = (req, res) -> fail("The handler should not be called");

    try (var ignored = makeServer("http", handler, instrumenter).start();
         var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write(sent.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      socket.shutdownOutput();

      assertEquals(new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII), "");
      assertEquals(instrumenter.getAcceptedRequests(), 0);
      assertEquals(instrumenter.getBadRequests(), 0);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @DataProvider
  public Object[][] emptyLineThenSilence() {
    return new Object[][]{
        // What happens, whether a request is served first, what the client sends before going quiet, closes counted
        {"an empty line on an idle connection", true, "\r\n", 0},
        {"half an empty line on an idle connection", true, "\r", 0},
        {"an empty line and the start of a request line on an idle connection", true, "\r\nG", 1},
        {"an empty line on a new connection", false, "\r\n", 1}
    };
  }

  @Test(dataProvider = "emptyLineThenSilence", groups = "timeouts")
  public void empty_line_then_silence_closes_by_timeout(String what, boolean serveFirst, String sent, int closedConnections)
      throws Exception {
    // Use case: Empty lines do not start a request. An idle connection that only receives them still ends as an
    // ordinary keep-alive expiry, while the first byte of a request line, or a connection that has not served a
    // request yet, makes the same silence a read timeout that is counted as an abnormal close.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    HTTPHandler handler = (req, res) -> res.setStatus(200);

    try (var ignored = makeServer("http", handler, instrumenter).withInitialReadTimeout(Duration.ofMillis(500))
                                                                .withKeepAliveTimeoutDuration(Duration.ofMillis(500))
                                                                .withSendDateHeader(false)
                                                                .start();
         var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      var in = socket.getInputStream();
      var out = socket.getOutputStream();

      // Optionally serve one request so the connection is idle between requests.
      if (serveFirst) {
        out.write("GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();
        assertEquals(readResponseHead(in), "HTTP/1.1 200 \r\nconnection: keep-alive\r\ncontent-length: 0\r\n\r\n");
      }

      // Send the bytes and go quiet. The server gives up after its timeout without writing anything.
      out.write(sent.getBytes(StandardCharsets.US_ASCII));
      out.flush();
      long start = System.currentTimeMillis();
      String response = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
      long elapsed = System.currentTimeMillis() - start;

      assertEquals(response, "", what);
      assertTrue(elapsed >= 400 && elapsed < 5_000, "The server closed the connection after [" + elapsed + "] ms");
      assertEquals(instrumenter.getAcceptedRequests(), serveFirst ? 1 : 0, what);
      assertEquals(instrumenter.getBadRequests(), 0, what);
      assertEquals(instrumenter.getClosedConnections(), closedConnections, what);
    }
  }

  @DataProvider
  public Object[][] emptyLinesBeforeFirstRequest() {
    String request = "GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n";
    return new Object[][]{
        // What is sent before the request line, the writes in order, whether the request is served
        {"the most empty lines allowed", List.of("\r\n".repeat(10) + request), true},
        {"one empty line more than allowed", List.of("\r\n".repeat(11) + request), false},
        {"the empty line over the limit arrives in a later write", List.of("\r\n".repeat(10), "\r\n" + request), false},
        {"an empty line on its own", List.of("\r\n", request), true},
        {"an empty line split across two writes", List.of("\r", "\n", request), true},
        {"a line feed without a carriage return", List.of("\n" + request), false},
        {"a carriage return without a line feed", List.of("\r" + request), false},
        {"two carriage returns and a line feed", List.of("\r\r\n" + request), false},
        {"a line feed before the carriage return", List.of("\n\r" + request), false},
        {"a space after an empty line", List.of("\r\n " + request), false},
        {"a space before an empty line", List.of(" \r\n" + request), false},
        {"a tab", List.of("\t" + request), false},
        {"a tab after an empty line", List.of("\r\n\t" + request), false}
    };
  }

  @Test(dataProvider = "emptyLinesBeforeFirstRequest")
  public void empty_lines_before_first_request(String what, List<String> writes, boolean served) throws Exception {
    // Use case: Up to a fixed number of empty lines before the request line are skipped however they are split across
    // reads. One line more, a line ending that is not a carriage return and line feed pair, or whitespace before the
    // method is rejected with 400 before the handler runs.
    // Spec: RFC 9112 §2.2.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var handled = new AtomicInteger();
    HTTPHandler handler = (req, res) -> {
      handled.incrementAndGet();
      res.setStatus(200);
    };

    try (var ignored = makeServer("http", handler, instrumenter).withSendDateHeader(false).start();
         var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      var in = socket.getInputStream();
      sendWrites(socket, writes);

      if (served) {
        // The request is served and the connection stays open.
        assertEquals(readResponseHead(in), "HTTP/1.1 200 \r\nconnection: keep-alive\r\ncontent-length: 0\r\n\r\n", what);
      } else {
        // The request is rejected and the connection is closed.
        String response = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        assertEquals(response, "HTTP/1.1 400 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n", what);
      }

      assertEquals(handled.get(), served ? 1 : 0, what);
      assertEquals(instrumenter.getBadRequests(), served ? 0 : 1, what);
    }
  }

  @Test(dataProvider = "schemes")
  public void empty_lines_skipped_on_each_scheme(String scheme) throws Exception {
    // Use case: Empty lines before the first request and after a request body are skipped on cleartext and TLS
    // listeners alike, and both requests are served.
    var observed = new CopyOnWriteArrayList<String>();
    HTTPHandler handler = (req, res) -> {
      String body = new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      observed.add(req.getMethod().name() + "|" + req.getPath() + "|" + body);
      res.setStatus(200);
    };

    try (var ignored = makeServer(scheme, handler).withSendDateHeader(false).start();
         var socket = makeClientSocket(scheme)) {
      socket.setSoTimeout(10_000);
      String requests = "\r\nPOST /first HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nContent-Length: 5\r\n\r\nhello\r\n"
          + "GET /second HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nConnection: close\r\n\r\n";
      String responses = sendAndReadUntilClose(socket, requests);

      assertEquals(responses, "HTTP/1.1 200 \r\nconnection: keep-alive\r\ncontent-length: 0\r\n\r\n"
          + "HTTP/1.1 200 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      assertEquals(observed, List.of("POST|/first|hello", "GET|/second|"));
    }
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

  /**
   * Writes each string to the socket in order, pausing after each one so the server reads it on its own.
   */
  private void sendWrites(Socket socket, List<String> writes) throws IOException {
    var out = socket.getOutputStream();
    for (String write : writes) {
      out.write(write.getBytes(StandardCharsets.US_ASCII));
      out.flush();
      sleep(100);
    }
  }
}
