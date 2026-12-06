/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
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
  public void leading_crlf_before_request_line_rejected() throws Exception {
    // Use case: An empty line before the request line is not skipped (RFC 9112 §2.2 SHOULD), so the request gets 400.
    withRequest("""
        \r
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """
    ).withHandler((req, res) -> fail("The handler should not be called"))
     .expectResponse("""
         HTTP/1.1 400 \r
         connection: close\r
         content-length: 0\r
         \r
         """);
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
  public void stray_crlf_after_keep_alive_body_rejected() throws Exception {
    // Use case: A stray empty line after a complete keep-alive request body is parsed as the start of the next request
    // and gets 400, after the first request has been served normally.
    var handled = new AtomicInteger();
    withRequest("""
        POST / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Content-Length: 5\r
        \r
        hello\r
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """
    ).withHandler((req, res) -> {
      handled.incrementAndGet();
      req.getInputStream().readAllBytes();
      res.setStatus(200);
    }).expectResponse("""
        HTTP/1.1 200 \r
        connection: keep-alive\r
        content-length: 0\r
        \r
        HTTP/1.1 400 \r
        connection: close\r
        content-length: 0\r
        \r
        """);
    assertEquals(handled.get(), 1);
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
