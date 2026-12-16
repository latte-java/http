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
 *
 * @author Daniel DeGroff
 */
public class HTTP11SocketTest extends BaseSocketTest {
  @Test(invocationCount = 100)
  public void bad_request() throws Exception {
    // Invalid HTTP header
    withRequest("""
        cat /etc/password\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  /**
   * Bare line feed (\n) instead of CRLF (\r\n) in the request line.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc9112#section-2.2">RFC 9112 Section 2.2</a>
   * <p>
   * The parser requires \r before \n. A bare \n in the request protocol state is rejected as an unexpected character.
   */
  @Test
  public void bare_line_feed() throws Exception {
    // Bare \n (missing \r) after the protocol version. The preamble parser only accepts \r as the transition from
    // RequestProtocol to RequestCR. A bare \n will cause a ParseException.
    withRequest("""
        GET / HTTP/1.1
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  /**
   * Header matching must be case-insensitive.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc9110#section-5.1">RFC 9110 Section 5.1</a>
   * <p>
   * Header field names are case-insensitive. Verify that uppercase "HOST" is accepted.
   */
  @Test(invocationCount = 100)
  public void case_insensitive_header_matching() throws Exception {
    withRequest("""
        GET / HTTP/1.1\r
        HOST: cyberdyne-systems.com\r
        CONTENT-TYPE: plain/text\r
        CONTENT-LENGTH: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 200 \r
        connection: keep-alive\r
        content-length: 0\r
        \r
        """);
  }

  @DataProvider(name = "chunk-extensions")
  public Object[][] chunkExtensions() {
    return new Object[][]{
        {";foo=bar"},          // Single extension
        {";foo"},              // Single extension, no value
        {";foo=\"\""},         // Single extension, empty quoted value
        {";foo=bar;bar=baz"},  // Two extensions
        {";foo=bar;bar"},      // Two extensions, second no value
        {";"},                 // No name. Looser than RFC 9112 §7.1.1, pinned in ChunkedInputStreamTest.
        {";foo="},             // Single extension, = with no value. Looser than the RFC as well.
        {";foo=bar;bar="},     // Two extensions, second has = with no value. Looser than the RFC as well.
    };
  }

  /**
   * RFC 9110 §7.6.1: Connection is a comma-separated list of tokens. A real-world request that wants to upgrade and
   * close after the upgrade response will send {@code Connection: close, upgrade}. Our server must honor the
   * {@code close} token and end the connection, even when other tokens appear alongside it.
   * <p>
   * Use case: client speaking HTTP/1.1 to a backend that emits something like {@code Connection: close, upgrade} when
   * it does not want the connection reused after this exchange. Misclassifying this as keep-alive would leak
   * connections and contradict the client's stated intent.
   */
  @Test
  public void connection_close_token_among_others_HTTP11() throws Exception {
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Connection: close, upgrade\r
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
   * Token-list parsing must not depend on token order. {@code Connection: upgrade, close} carries the same intent as
   * {@code Connection: close, upgrade} — close after this response.
   * <p>
   * Use case: defensive — different proxies/clients emit tokens in different orders. A server that only honored the
   * first token would misbehave depending on upstream ordering.
   */
  @Test
  public void connection_close_token_last_HTTP11() throws Exception {
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Connection: upgrade, close\r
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
   * Header field values are case-insensitive for token-list comparisons (RFC 9110 §5.6.2). {@code Connection: Close}
   * with a capital C must be honored exactly like the lowercase form.
   * <p>
   * Use case: hand-rolled clients and some legacy stacks emit title-cased token values. A case-sensitive comparison
   * would silently keep the connection alive against the client's intent.
   */
  @Test
  public void connection_close_case_insensitive_HTTP11() throws Exception {
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Connection: Close\r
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
   * Multiple Connection header lines are semantically equivalent to a single header with comma-joined values per RFC
   * 9110 §5.3. The server must aggregate tokens across all Connection lines.
   * <p>
   * Use case: clients or intermediaries sometimes emit one header per token — {@code Connection: upgrade} on one line,
   * {@code Connection: close} on another. Treating only the first header would leak the connection.
   */
  @Test
  public void connection_close_split_across_headers_HTTP11() throws Exception {
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Connection: upgrade\r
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
   * Connection: close on HTTP/1.1 should result in a 200 and the response should include connection: close.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc9112#section-9.6">RFC 9112 Section 9.6</a>
   */
  @Test
  public void connection_close() throws Exception {
    withRequest("""
        GET / HTTP/1.1\r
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
   * Control characters (e.g., NUL) are not allowed in header names.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc9110#section-5.1">RFC 9110 Section 5.1</a>
   * <p>
   * Header field names must be token characters. Control characters are not token characters.
   */
  @Test
  public void control_characters_in_header_name() throws Exception {
    // NUL byte (0x00) in header name. The parser only accepts token characters for header names.
    withRequest("GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nX-Bad\0Header: value\r\nContent-Length: {contentLength}\r\n\r\n{body}"
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @DataProvider
  public Object[][] headerSizeBoundary() {
    return new Object[][]{
        // Maximum header size relative to the preamble length, expected response
        {0, """
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-length: 0\r
            \r
            """},
        {-1, """
            HTTP/1.1 431 \r
            connection: close\r
            content-length: 0\r
            \r
            """}
    };
  }

  @Test(dataProvider = "headerSizeBoundary")
  public void header_size_at_max_boundary(int maximumRelativeToPreamble, String expectedResponse) throws Exception {
    // Use case: A preamble exactly as long as the configured maximum header size is served, and the same preamble is
    // rejected with 431 once the maximum is one byte smaller.
    String request = "GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n";
    int preambleLength = request.getBytes(StandardCharsets.UTF_8).length;

    withRequest(request)
        .withMaxRequestHeaderSize(preambleLength + maximumRelativeToPreamble)
        .expectResponse(expectedResponse);
  }

  @DataProvider
  public Object[][] rejectedRequests() {
    return new Object[][]{
        // Why the request is rejected, the request, expected status, expected headers besides the ones every error
        // response has
        {"identity is not a supported content coding", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Content-Encoding: identity\r
            Content-Length: {contentLength}\r
            \r
            {body}""", 415, "accept-encoding: gzip, deflate\r\n"},
        {"one unsupported member fails a content coding list", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Content-Encoding: gzip, br\r
            Content-Length: {contentLength}\r
            \r
            {body}""", 415, "accept-encoding: gzip, deflate\r\n"},
        {"an unsupported content coding is rejected on a request with no body",
            "GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nContent-Encoding: br\r\n\r\n", 415, "accept-encoding: gzip, deflate\r\n"},
        {"an undecodable charset is rejected before an unsupported content coding", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Content-Encoding: br\r
            Content-Type: text/plain; charset=bogus\r
            Content-Length: {contentLength}\r
            \r
            {body}""", 400, ""},
        {"a Content-Length list of identical values is not collapsed", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Content-Length: 5, 5\r
            \r
            hello""", 400, ""},
        {"two Content-Length headers with the same value are not merged", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Content-Length: {contentLength}\r
            Content-Length: {contentLength}\r
            \r
            {body}""", 400, ""},
        {"DEL is not a field-value character", "GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nX-Bad: a\u007Fb\r\n\r\n", 400, ""},
        {"the request target must be ASCII", "GET /caf\u00e9 HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n", 400, ""}
    };
  }

  @Test(dataProvider = "rejectedRequests")
  public void invalid_request_rejected(String reason, String request, int expectedStatus, String expectedHeaders) throws Exception {
    // Use case: A request the parser or validator does not accept gets the matching error status, the connection is
    // closed, and the handler never runs. Only a request rejected for its content coding gets a header besides the
    // ones every error response has, and it lists the codings the server decodes.
    withRequest(request)
        .withHandler((req, res) -> fail("The handler should not be called"))
        .expectResponse("HTTP/1.1 " + expectedStatus + " \r\nconnection: close\r\n" + expectedHeaders + "content-length: 0\r\n\r\n");
  }

  @Test
  public void content_encoding_stacked_gzip_decoded() throws Exception {
    // Use case: A body encoded twice with the same supported coding is decoded once per listed coding, so the handler
    // reads the original bytes.
    String text = "These pretzels are making me thirsty.";
    var received = new AtomicReference<String>();
    HTTPHandler handler = (req, res) -> {
      received.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
      res.setStatus(200);
    };

    try (var ignore = makeServer("http", handler).withSendDateHeader(false).start();
         var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);

      // Send a body gzipped twice, listing gzip twice.
      byte[] payload = gzip(gzip(text.getBytes(StandardCharsets.UTF_8)));
      String preamble = "POST / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nContent-Encoding: gzip, gzip\r\n"
          + "Content-Length: " + payload.length + "\r\nConnection: close\r\n\r\n";
      var out = socket.getOutputStream();
      out.write(preamble.getBytes(StandardCharsets.US_ASCII));
      out.write(payload);
      out.flush();

      // The request succeeds and the handler saw the fully decoded body.
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertEquals(response, "HTTP/1.1 200 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      assertEquals(received.get(), text);
    }
  }

  @Test
  public void content_encoding_without_body_accepted() throws Exception {
    // Use case: A supported Content-Encoding on a request with no body is accepted and the handler reads an empty
    // body.
    var bodyLength = new AtomicInteger(-1);
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Encoding: gzip\r
        \r
        """
    ).withHandler((req, res) -> {
      bodyLength.set(req.getInputStream().readAllBytes().length);
      res.setStatus(200);
    }).expectResponse("""
        HTTP/1.1 200 \r
        connection: keep-alive\r
        content-length: 0\r
        \r
        """);
    assertEquals(bodyLength.get(), 0);
  }

  @Test
  public void content_length_max_long_accepted() throws Exception {
    // Use case: The largest Content-Length that fits in a long passes validation and reaches the handler unchanged.
    var contentLength = new AtomicReference<Long>();
    HTTPHandler handler = (req, res) -> {
      contentLength.set(req.getContentLength());
      res.setStatus(200);
    };

    try (var ignore = makeServer("http", handler).withSendDateHeader(false).start();
         var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);

      // Declare the body length but never send it; the handler does not read the body.
      String request = "POST / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nContent-Length: " + Long.MAX_VALUE
          + "\r\nConnection: close\r\n\r\n";
      String response = sendAndReadUntilClose(socket, request);
      assertEquals(response, "HTTP/1.1 200 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      assertEquals(contentLength.get(), Long.valueOf(Long.MAX_VALUE));
    }
  }

  /**
   * Duplicate Content-Length headers with different values.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc9112#section-6.3">RFC 9112 Section 6.3</a>
   * <p>
   * If multiple Content-Length headers are received, the server must reject the message.
   */
  @Test
  public void duplicate_content_length_different_values() throws Exception {
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        Content-Length: 20\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @DataProvider
  public Object[][] contentTypesWithOddParameters() {
    return new Object[][]{
        // An empty parameter, which RFC 9110 section 5.6.6 allows.
        {"text/plain;;charset=UTF-8"},
        // An extended parameter that ends before its value.
        {"text/plain; a*'"},
        // A quote that is never closed.
        {"text/plain; a=\""},
    };
  }

  @Test(dataProvider = "contentTypesWithOddParameters")
  public void content_type_with_odd_parameter(String contentType) throws Exception {
    // Use case: A Content-Type with an empty or malformed parameter is served, and the connection stays open.
    withRequest("""
        POST / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: {contentType}\r
        Content-Length: {contentLength}\r
        \r
        {body}""".replace("{contentType}", contentType)
    ).expectResponse("""
        HTTP/1.1 200 \r
        connection: keep-alive\r
        content-length: 0\r
        \r
        """);
  }

  @Test
  public void content_type_with_percent_sign_in_charset() throws Exception {
    // Use case: A percent sign in a Content-Type parameter is not an escape, so a charset that holds one is an unknown
    // charset and gets the same 400.
    withRequest("""
        POST / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: text/plain; charset=%zz\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test
  public void content_type_with_unknown_charset() throws Exception {
    // Use case: A Content-Type with an unknown charset gets a 400 and the connection is closed.
    // Other servers such as Jetty and Tomcat are more lenient: they accept the request and only fail or fall back when
    // the body is decoded. No spec requires the 400, so this could be relaxed.
    withRequest("""
        POST / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: text/plain; charset=bogus\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test
  public void duplicate_cookie_name_first_wins() throws Exception {
    // Use case: Two cookies with the same name in one Cookie header reach the handler in the order sent, and the first
    // is the one returned for that name.
    var first = new AtomicReference<String>();
    var all = new AtomicReference<List<String>>();
    HTTPHandler handler = (req, res) -> {
      first.set(req.getCookie("session").value);
      all.set(req.getCookies("session").stream().map(c -> c.value).toList());
      res.setStatus(200);
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Cookie: session=first; theme=dark; session=second\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-length: 0\r
            \r
            """);

    assertEquals(first.get(), "first");
    assertEquals(all.get(), List.of("first", "second"));
  }

  @Test
  public void duplicate_cookie_name_split_across_headers_first_wins() throws Exception {
    // Use case: Two cookies with the same name sent in separate Cookie header lines reach the handler in the order
    // sent, and the first is the one returned for that name.
    var first = new AtomicReference<String>();
    var all = new AtomicReference<List<String>>();
    var headerValues = new AtomicReference<List<String>>();
    HTTPHandler handler = (req, res) -> {
      first.set(req.getCookie("session").value);
      all.set(req.getCookies("session").stream().map(c -> c.value).toList());
      headerValues.set(List.copyOf(req.getHeaders(HTTPValues.Headers.Cookie)));
      res.setStatus(200);
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Cookie: session=first; theme=dark\r
        Cookie: session=second\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-length: 0\r
            \r
            """);

    assertEquals(first.get(), "first");
    assertEquals(all.get(), List.of("first", "second"));
    assertEquals(headerValues.get(), List.of("session=first; theme=dark", "session=second"));
  }

  @Test
  public void multipart_without_boundary_body_not_parsed() throws Exception {
    // Use case: A multipart Content-Type with no boundary is served normally when the handler never parses the body as
    // form data.
    withRequest("""
        POST / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: multipart/form-data\r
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
  public void multipart_without_boundary_body_parsed() throws Exception {
    // Use case: A multipart Content-Type with no boundary gets a 400 and the connection is closed when the handler
    // parses the body as form data.
    withRequest("""
        POST / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: multipart/form-data\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).withHandler((req, res) -> {
      req.getFormData();
      res.setStatus(200);
    }).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test
  public void signed_content_length() throws Exception {
    // Use case: A Content-Length with a sign character isn't all digits, so the request is rejected with 400 and the
    // connection is closed.
    // Spec: RFC 9110 §8.6.
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: +{contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test(invocationCount = 100)
  public void duplicate_host_header() throws Exception {
    // Duplicate Host header
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test(invocationCount = 100)
  public void duplicate_host_header_withTransferEncoding() throws Exception {
    // Duplicate Host header w/ Transfer-Encoding instead of Content-Length
    // - In this case the Transfer-Encoding is only to ensure we can correctly drain the InputStream so the client can read the response.
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Transfer-Encoding: chunked\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @DataProvider
  public Object[][] emptyFramingHeaders() {
    return new Object[][]{
        // Which framing header is empty, the request
        {"Content-Length with nothing after the colon", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Content-Length:\r
            \r
            """},
        {"Content-Length with only spaces and tabs after the colon", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Content-Length: \t \r
            \r
            """},
        {"Transfer-Encoding with nothing after the colon", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Transfer-Encoding:\r
            \r
            """},
        {"Transfer-Encoding with only spaces and tabs after the colon", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Transfer-Encoding: \t \r
            \r
            """},
        {"empty Content-Length alongside a chunked Transfer-Encoding", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Content-Length:\r
            Transfer-Encoding: chunked\r
            \r
            0\r
            \r
            """},
        {"empty Transfer-Encoding alongside a valid Content-Length", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Transfer-Encoding:\r
            Content-Length: 5\r
            \r
            hello"""},
        {"empty Content-Length alongside a valid Content-Length", """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Content-Length:\r
            Content-Length: 5\r
            \r
            hello"""}
    };
  }

  @Test(dataProvider = "emptyFramingHeaders")
  public void empty_framing_header_rejected(String reason, String request) throws Exception {
    // Use case: A Content-Length or Transfer-Encoding header with no value is invalid framing, alone or next to the
    // other framing header, so the request is rejected with 400 before the handler runs and the connection is closed.
    // Spec: RFC 9110 §8.6, RFC 9112 §6.1 and §6.3.
    var handlerCalled = new AtomicBoolean(false);
    withRequest(request)
        .withHandler((_, res) -> {
          handlerCalled.set(true);
          res.setStatus(200);
        })
        .expectResponse("""
            HTTP/1.1 400 \r
            connection: close\r
            content-length: 0\r
            \r
            """);
    assertFalse(handlerCalled.get(), reason);
  }

  @Test
  public void empty_non_framing_header_accepted() throws Exception {
    // Use case: A header that isn't a framing header and has no value is still ignored, so the request is served and
    // the handler sees the header as absent.
    var handlerCalled = new AtomicBoolean(false);
    var names = new AtomicReference<Set<String>>();
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        X-Foo:\r
        X-Bar: \t \r
        \r
        """)
        .withHandler((req, res) -> {
          handlerCalled.set(true);
          names.set(Set.copyOf(req.getHeaders().keySet()));
          res.setStatus(200);
        })
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-length: 0\r
            \r
            """);
    assertTrue(handlerCalled.get());
    assertEquals(names.get(), Set.of("host"));
  }

  /**
   * RFC 6265 section 4.1.1 allows an empty cookie-value, and a user agent sends back the empty value it stored as
   * {@code name=} (section 5.4).
   */
  @Test
  public void empty_cookie_value_reaches_handler() throws Exception {
    // Use case: Cookies sent with an empty value reach the handler with an empty-string value, in the middle and at the
    // end of the Cookie header, and an empty first duplicate is the one returned for its name.
    var session = new AtomicReference<String>();
    var all = new AtomicReference<List<String>>();
    var trailing = new AtomicReference<String>();
    var names = new AtomicReference<List<String>>();
    HTTPHandler handler = (req, res) -> {
      session.set(req.getCookie("session").value);
      all.set(req.getCookies("session").stream().map(c -> c.value).toList());
      trailing.set(req.getCookie("csrf").value);
      names.set(req.getCookies().stream().map(c -> c.name).toList());
      res.setStatus(200);
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Cookie: session=; theme=dark; session=other; csrf=\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-length: 0\r
            \r
            """);

    assertEquals(session.get(), "");
    assertEquals(all.get(), List.of("", "other"));
    assertEquals(trailing.get(), "");
    assertEquals(names.get(), List.of("session", "theme", "csrf"));
  }

  /**
   * Defensive override: when the handler sets both Content-Length and Transfer-Encoding but writes no bytes, TE-wins
   * strips the CL first, then the GET defensive path strips the unused TE and forces Content-Length: 0 so the client
   * does not wait for either framing.
   */
  @Test(dataProvider = "forwardedHosts")
  public void forwarded_host(String why, String forwardedHost, String expectedHost, String expectedBaseURL, boolean ignored)
      throws Exception {
    // Use case: An X-Forwarded-Host that is a host with an optional port replaces the host and base URL of the
    // request, also for an IPv6 address in square brackets. One that isn't is ignored: the handler reads the host of
    // the Host header, and the server logs once, at debug level, that it ignored the header.
    var actual = new AtomicReference<String>();
    var logged = new CopyOnWriteArrayList<String>();
    try (var ignore = captureServerLog("Ignoring the X-Forwarded-Host header", logged)) {
      withRequest("GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nX-Forwarded-Host: " + forwardedHost + "\r\n\r\n")
          .withHandler((req, res) -> {
            actual.set(req.getHost() + " " + req.getBaseURL());
            res.setStatus(200);
          })
          .expectResponse("""
              HTTP/1.1 200 \r
              connection: keep-alive\r
              content-length: 0\r
              \r
              """);
    }

    assertEquals(actual.get(), expectedHost + " " + expectedBaseURL, why);
    assertEquals(logged, ignored ? List.of("FINE " + forwardedHost) : List.of(), why);
  }

  @DataProvider
  public Object[][] forwardedHosts() {
    return new Object[][]{
        // What the forwarded value is, the X-Forwarded-Host value, the host and base URL the handler reads, whether
        // the header is ignored
        {"user information and a path", "cyberdyne-systems.com@skynet.example/x", "cyberdyne-systems.com", "http://cyberdyne-systems.com", true},
        {"a port that is not a number", "skynet.example:http", "cyberdyne-systems.com", "http://cyberdyne-systems.com", true},
        {"an IPv6 address without square brackets", "::1", "cyberdyne-systems.com", "http://cyberdyne-systems.com", true},
        {"a name with a port", "skynet.example:8443", "skynet.example", "http://skynet.example:8443", false},
        {"an IPv6 address", "[2001:db8::1]", "[2001:db8::1]", "http://[2001:db8::1]", false},
        {"an IPv6 address with a port", "[::1]:8443", "[::1]", "http://[::1]:8443", false}
    };
  }

  @Test
  public void get_handlerSetsBothContentLengthAndTransferEncoding_noWrite_defensiveContentLengthZero() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.setContentLength(50L);
      res.setHeader(HTTPValues.Headers.TransferEncoding, HTTPValues.TransferEncodings.Chunked);
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-length: 0\r
            \r
            """);
  }

  /**
   * GET handler that sets both Content-Length and Transfer-Encoding: chunked, then writes bytes. TE wins: CL must be
   * stripped, and the body must be chunk-framed on the wire.
   */
  @Test
  public void get_handlerSetsBothContentLengthAndTransferEncoding_writes_contentLengthStripped() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.setContentLength(8L);
      res.setHeader(HTTPValues.Headers.TransferEncoding, HTTPValues.TransferEncodings.Chunked);
      res.getOutputStream().write("abcdefgh".getBytes(StandardCharsets.UTF_8));
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            transfer-encoding: chunked\r
            \r
            8\r
            abcdefgh\r
            0\r
            \r
            """);
  }

  /**
   * GET handler that sets Transfer-Encoding: chunked but writes nothing. The server must strip the unused TE header and
   * force Content-Length: 0 (defensive override).
   */
  @Test
  public void get_handlerSetsTransferEncodingChunked_noWrite_strippedForContentLengthZero() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.setHeader(HTTPValues.Headers.TransferEncoding, HTTPValues.TransferEncodings.Chunked);
      // Writes nothing.
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-length: 0\r
            \r
            """);
  }

  /**
   * GET handler that explicitly sets Transfer-Encoding: chunked and writes bytes. The server must wrap the output
   * delegate in ChunkedOutputStream, so the bytes are chunk-framed on the wire — not emitted raw.
   */
  @Test
  public void get_handlerSetsTransferEncodingChunked_writesBytes_serverChunksFrames() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.setHeader(HTTPValues.Headers.TransferEncoding, HTTPValues.TransferEncodings.Chunked);
      res.getOutputStream().write("abcdefgh".getBytes(StandardCharsets.UTF_8));
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            transfer-encoding: chunked\r
            \r
            8\r
            abcdefgh\r
            0\r
            \r
            """);
  }

  /**
   * GET to a 204 handler that sets Content-Length: 50 and writes nothing. The header must be stripped.
   */
  @Test
  public void get_status204_handlerSetsContentLength_stripped() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setStatus(204);
      res.setContentLength(50L);
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 204 \r
            connection: keep-alive\r
            \r
            """);
  }

  /**
   * GET to a 204 handler that writes bytes. The body must be suppressed, and neither content-length nor
   * transfer-encoding should appear in the preamble (RFC 9110 §15.3.5).
   */
  @Test
  public void get_status204_handlerWritesBytes_bodySuppressed() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setStatus(204);
      res.getOutputStream().write("0123456789".getBytes(StandardCharsets.UTF_8));
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 204 \r
            connection: keep-alive\r
            \r
            """);
  }

  /**
   * GET to a 304 handler that sets Content-Length: 50 and writes nothing. The header must be stripped.
   */
  @Test
  public void get_status304_handlerSetsContentLength_stripped() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setStatus(304);
      res.setContentLength(50L);
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 304 \r
            connection: keep-alive\r
            \r
            """);
  }

  /**
   * Status 304 must not carry Transfer-Encoding per RFC 9110 §15.4.5. If the handler tries to set one, the server
   * strips it.
   */
  @Test
  public void get_status304_handlerSetsTransferEncoding_stripped() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setStatus(304);
      res.setHeader(HTTPValues.Headers.TransferEncoding, HTTPValues.TransferEncodings.Chunked);
    };

    withRequest("""
        GET /etag HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 304 \r
            connection: keep-alive\r
            \r
            """);
  }

  /**
   * GET to a 304 handler that writes bytes. The body must be suppressed, and neither content-length nor
   * transfer-encoding should appear in the preamble (RFC 9110 §15.4.5).
   */
  @Test
  public void get_status304_handlerWritesBytes_bodySuppressed() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setStatus(304);
      res.getOutputStream().write("cached content".getBytes(StandardCharsets.UTF_8));
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """)
        .withHandler(handler)
        .expectResponse("""
            HTTP/1.1 304 \r
            connection: keep-alive\r
            \r
            """);
  }

  @Test
  public void header_value_obs_text_accepted() throws Exception {
    // Use case: Bytes at or above 0x80 (obs-text) are accepted in a header value and the handler sees them decoded as
    // UTF-8.
    var value = new AtomicReference<String>();
    withRequest("GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nX-Name: café\r\n\r\n")
        .withHandler((req, res) -> {
          value.set(req.getHeader("X-Name"));
          res.setStatus(200);
        })
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-length: 0\r
            \r
            """);
    assertEquals(value.get(), "café");
  }

  /**
   * Header exceeding the maximum request header size.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc6585#section-5">RFC 6585 Section 5</a>
   * <p>
   * When the total preamble (request line + headers) exceeds the configured maximum, the server returns 431.
   */
  @Test
  public void header_exceeding_max_header_size() throws Exception {
    // Create a header value that, combined with the rest of the preamble, exceeds the configured max.
    String longValue = "x".repeat(300);
    withRequest("GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nX-Large: " + longValue + "\r\nContent-Length: {contentLength}\r\n\r\n{body}"
    ).withMaxRequestHeaderSize(256)
     .expectResponse("""
         HTTP/1.1 431 \r
         connection: close\r
         content-length: 0\r
         \r
         """);
  }

  /**
   * Host header requirements. Must be provided and not duplicated.
   * </p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc7230#section-5.4">RFC 7230 Section 5.4</a>
   * </p>
   * <pre>
   *   A server MUST respond with a 400 (Bad Request) status code to any
   *    HTTP/1.1 request message that lacks a Host header field and to any
   *    request message that contains more than one Host header field or a
   *    Host header field with an invalid field-value.
   * </pre>
   */
  @Test(dataProvider = "invalidHostValues")
  public void host_header_invalid_value(String why, String host) throws Exception {
    // Use case: A Host header that is not a host with an optional port is rejected as a bad request, the connection is
    // closed and the handler never runs, so nothing but a host and a port reaches the request's host or base URL.
    // Spec: RFC 9112 §3.2.
    withRequest("GET / HTTP/1.1\r\nHost: " + host + "\r\n\r\n")
        .withHandler((req, res) -> fail("The handler should not be called for a Host with " + why))
        .expectResponse("""
            HTTP/1.1 400 \r
            connection: close\r
            content-length: 0\r
            \r
            """);
  }

  @DataProvider
  public Object[][] invalidHostValues() {
    return new Object[][]{
        // What the value has that a host with an optional port can't have, the Host value
        {"user information", "admin@cyberdyne-systems.com"},
        {"user information with a password", "admin:secret@cyberdyne-systems.com"},
        {"another host after a port and an at sign", "cyberdyne-systems.com:443@skynet.example"},
        {"a path", "cyberdyne-systems.com/path"},
        {"a query", "cyberdyne-systems.com?name=value"},
        {"a scheme", "http://cyberdyne-systems.com"},
        {"a comma followed by a space", "cyberdyne-systems.com, skynet.example"},
        {"a space", "cyberdyne systems.com"},
        {"a port that is not a number", "cyberdyne-systems.com:http"},
        {"a port followed by letters", "cyberdyne-systems.com:80a"},
        {"a port above the highest port", "cyberdyne-systems.com:65536"},
        {"two ports", "cyberdyne-systems.com:80:8080"},
        {"a port and no host", ":8080"},
        {"an IPv6 address without square brackets", "::1"},
        {"an IPv6 address without the closing bracket", "[::1"},
        {"text after an IPv6 address", "[::1]skynet.example"},
        {"a percent sign that does not encode an octet", "cyberdyne%systems.com"}
    };
  }

  @Test(invocationCount = 100)
  public void host_header_required() throws Exception {
    // Host header is required, return 400 if not provided
    withRequest("""
        GET / HTTP/1.1\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test(invocationCount = 100)
  public void host_header_required_with_X_Forwarded_Host() throws Exception {
    // Ensure that X-Forwarded-Host doesn't count for the Host header
    withRequest("""
        GET / HTTP/1.1\r
        X-Forwarded-Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test(dataProvider = "validHostValues")
  public void host_header_valid_value(String why, String host, String expectedHost, int expectedPort, String expectedBaseURL)
      throws Exception {
    // Use case: A Host header that is a registered name, an IPv4 address or an IPv6 address in square brackets, with or
    // without a port, is served, and the handler reads the host, the port and the base URL the client sent.
    // Spec: RFC 9110 §7.2, RFC 3986 §3.2.2.
    var actual = new AtomicReference<String>();
    withRequest("GET / HTTP/1.1\r\nHost: " + host + "\r\n\r\n")
        .withHandler((req, res) -> {
          actual.set(req.getHost() + " " + req.getPort() + " " + req.getBaseURL());
          res.setStatus(200);
        })
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-length: 0\r
            \r
            """);
    assertEquals(actual.get(), expectedHost + " " + expectedPort + " " + expectedBaseURL, why);
  }

  @DataProvider
  public Object[][] validHostValues() {
    return new Object[][]{
        // What the value is, the Host value, then the host, port and base URL the handler reads
        {"a name", "cyberdyne-systems.com", "cyberdyne-systems.com", 80, "http://cyberdyne-systems.com"},
        {"a name with a port", "cyberdyne-systems.com:8080", "cyberdyne-systems.com", 8080, "http://cyberdyne-systems.com:8080"},
        {"a name in upper case", "CYBERDYNE-Systems.com:8080", "CYBERDYNE-Systems.com", 8080, "http://cyberdyne-systems.com:8080"},
        {"a name with a trailing dot", "cyberdyne-systems.com.", "cyberdyne-systems.com.", 80, "http://cyberdyne-systems.com."},
        {"a name with an underscore", "sky_net.internal:9000", "sky_net.internal", 9000, "http://sky_net.internal:9000"},
        {"a name with a percent-encoded octet", "caf%C3%A9.example", "caf%C3%A9.example", 80, "http://caf%c3%a9.example"},
        {"a name with a comma, which stays one host name", "cyberdyne-systems.com,skynet.example", "cyberdyne-systems.com,skynet.example", 80,
            "http://cyberdyne-systems.com,skynet.example"},
        {"an IPv4 address with a port", "127.0.0.1:4242", "127.0.0.1", 4242, "http://127.0.0.1:4242"},
        {"an IPv6 address", "[2001:db8::1]", "[2001:db8::1]", 80, "http://[2001:db8::1]"},
        {"an IPv6 address with a port", "[::1]:4242", "[::1]", 4242, "http://[::1]:4242"},
        {"an IPv6 address with a zone and a port", "[fe80::1%eth0]:4242", "[fe80::1%eth0]", 4242, "http://[fe80::1%eth0]:4242"}
    };
  }

  /**
   * HTTP/1.0 with Host header should be accepted. HTTP/1.0 defaults to Connection: close.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc9112#section-7.2">RFC 9112 Section 7.2</a>
   */
  @Test
  public void http_1_0_with_host() throws Exception {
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
  }

  /**
   * HTTP/1.0 without Host header.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc9112#section-7.2">RFC 9112 Section 7.2</a>
   * <p>
   * Per the RFC, a server should accept HTTP/1.0 requests without a Host header. However, this server requires Host for
   * all protocol versions. This test documents the current behavior (400).
   */
  @Test
  public void http_1_0_without_host() throws Exception {
    withRequest("""
        GET / HTTP/1.0\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  /**
   * Content-Length header requirements for size.
   * </p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc7230#section-3.3.2">RFC 7230 Section 3.3.2</a>
   * </p>
   * <pre>
   *   Any Content-Length field value greater than or equal to zero is
   *    valid.  Since there is no predefined limit to the length of a
   *    payload, a recipient MUST anticipate potentially large decimal
   *    numerals and prevent parsing errors due to integer conversion
   *    overflows (Section 9.3).
   * </pre>
   */
  @Test(invocationCount = 100)
  public void invalid_content_length() throws Exception {
    // In this implementation the Content-Length is stored as a long, and as such we will take a Number Format Exception if the number exceeds Long.MAX_VALUE.
    // - The above-mentioned RFC does indicate we should account for this - Long.MAX_VALUE is 2^63 - 1, which seems like a reasonable limit.

    // Too large, we will take a NumberFormatException and set this value to null in the request.
    // - The validator treats a Content-Length header that did not parse as invalid and returns 400.
    withRequest(("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: 9223372036854775808\r
        \r
        {body}""")
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);

    // Negative
    withRequest(("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: -1\r
        \r
        {body}""")
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);

    // Max Long - but negative
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: -9223372036854775807\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  /**
   * Protocol Versioning requirements
   * </p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc7230#section-2.6">RFC 7230 Section 2.6</a>
   * </p>
   */
  @Test(invocationCount = 100)
  public void invalid_version() throws Exception {
    // Invalid: HTTP/1
    // - missing the '.' (dot) and the second digit.
    withRequest("""
        GET / HTTP/1\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse(
        """
            HTTP/1.1 505 \r
            connection: close\r
            content-length: 0\r
            \r
            """);

    // Invalid: HTTP/1.
    // - missing the minor version digit
    withRequest("""
        GET / HTTP/1.\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 505 \r
        connection: close\r
        content-length: 0\r
        \r
        """);

    // Invalid: HTTP/1.2
    withRequest("""
        GET / HTTP/1.2\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 505 \r
        connection: close\r
        content-length: 0\r
        \r
        """);

    // Invalid: HTTP/9.9
    withRequest("""
        GET / HTTP/9.9\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 505 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test(invocationCount = 100)
  public void keepAlive_bodyNeverRead() throws Exception {
    // Use case: Using keep alive, and the request handler doesn't read the payload.
    // - Ensure the HTTP worker is able to drain the bytes so the next request starts with an empty byte array.
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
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

  @Test(invocationCount = 100)
  public void mangled_version() throws Exception {
    // HTTP reversed does not begin with HTTP/
    // - This will fail during the preamble parsing, so we are not returning a 505 in this case. My opinion is that
    //   this is not an invalid protocol version, it is simply a malformed request.
    withRequest("""
        GET / PTTH/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);

    // Repeated allowed characters, does not begin with HTTP/
    // - This will fail during the preamble parsing, so we are not returning a 505 in this case. My opinion is that
    //   this is not an invalid protocol version, it is simply a malformed request.
    withRequest("""
        GET / HHHH/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test(invocationCount = 100)
  public void missing_protocol() throws Exception {
    // - This will fail during the preamble parsing, so we are not returning a 505 in this case. My opinion is that
    //   this is not an invalid protocol version, it is simply a malformed request.
    withRequest("""
        GET /\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  /**
   * NUL byte (0x00) in the request URI path.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc9112#section-3">RFC 9112 Section 3</a>
   * <p>
   * NUL (0x00) is not a valid URI character. The parser requires characters in the range 0x21-0x7E.
   */
  @Test
  public void nul_bytes_in_request_line() throws Exception {
    withRequest("GET /\0path HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nContent-Length: {contentLength}\r\n\r\n{body}"
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  /**
   * Obsolete line folding (obs-fold) in header values.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc9112#section-5.2">RFC 9112 Section 5.2</a>
   * <p>
   * Obs-fold (continuation line starting with SP or HTAB) is deprecated. After a header line's \r\n, the parser expects
   * either a token character (next header name) or \r (end of headers). A space causes a ParseException.
   */
  @Test
  public void obs_fold() throws Exception {
    // Header continuation line (obs-fold): value followed by \r\n then a space-prefixed continuation.
    // The parser does not support obs-fold and rejects the SP after the header LF.
    withRequest("GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nX-Custom: value\r\n continued\r\nContent-Length: {contentLength}\r\n\r\n{body}"
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  @Test(dataProvider = "chunk-extensions", invocationCount = 100)
  public void transfer_encoding_chunked_extensions(String chunkExtension) throws Exception {
    // Ensure we can properly ignore chunked extensions
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Transfer-Encoding: chunked\r
        \r
        {body}"""
    ).withChunkedExtension(chunkExtension)
     .expectResponse("""
         HTTP/1.1 200 \r
         connection: keep-alive\r
         content-length: 0\r
         \r
         """);
  }

  /**
   * A request that carries both Content-Length and Transfer-Encoding is rejected as 400. Per RFC 9112 §6.1, such a
   * message is ambiguous — different intermediaries resolve the precedence differently — and is a classic
   * request-smuggling primitive (see docs/design/2026-04-20-audit.md Vuln 1). Silently stripping Content-Length (RFC
   * 7230's older guidance) is unsafe because a front-end proxy that honored Content-Length would desync from this
   * server.
   */
  @Test(invocationCount = 250)
  public void transfer_encoding_content_length() throws Exception {
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type: plain/text\r
        Content-Length: {contentLength}\r
        Transfer-Encoding: chunked\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }

  /**
   * URI exceeding the maximum request header size.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc9110#section-15.5.15">RFC 9110 Section 15.5.15</a>
   * <p>
   * Note: the server does not have a separate URI length limit. The URI is part of the preamble, which is bounded by
   * maxRequestHeaderSize. Exceeding this limit returns 431 (Request Header Fields Too Large) rather than the
   * RFC-specified 414 (URI Too Long). This test documents the current behavior.
   */
  @Test
  public void uri_exceeding_max_header_size() throws Exception {
    String longPath = "/" + "a".repeat(300);
    withRequest("GET " + longPath + " HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nContent-Length: {contentLength}\r\n\r\n{body}"
    ).withMaxRequestHeaderSize(256)
     .expectResponse("""
         HTTP/1.1 431 \r
         connection: close\r
         content-length: 0\r
         \r
         """);
  }

  /**
   * Whitespace before the header name colon.
   * <p>
   * See <a href="https://www.rfc-editor.org/rfc/rfc9112#section-5.1">RFC 9112 Section 5.1</a>
   * <p>
   * No whitespace is allowed between the header field-name and colon. The parser rejects a space in the HeaderName
   * state since it is not a token character.
   */
  @Test
  public void whitespace_before_header_colon() throws Exception {
    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Type : plain/text\r
        Content-Length: {contentLength}\r
        \r
        {body}"""
    ).expectResponse("""
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
  }
}
