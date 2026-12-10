/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import static org.testng.Assert.*;

public class RequestTrailersTest extends BaseSocketTest {
  @Test
  public void chunked_request_trailers_visible_after_close() throws Exception {
    // Use case: A handler that closes a chunked body without reading it still sees the request trailers.
    AtomicReference<Map<String, List<String>>> seen = new AtomicReference<>();
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().close();
      seen.set(req.getTrailerMap());
      res.setStatus(200);
    };

    withRequest("""
        POST /trailers HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Transfer-Encoding: chunked\r
        \r
        5\r
        hello\r
        0\r
        X-Checksum: abc123\r
        \r
        """)
        .withHandler(handler)
        .expectResponseSubstring("HTTP/1.1 200 ");

    assertEquals(seen.get(), Map.of("x-checksum", List.of("abc123")));
  }

  @Test
  public void chunked_request_trailers_visible_to_handler() throws Exception {
    AtomicReference<Map<String, List<String>>> seen = new AtomicReference<>();
    HTTPHandler handler = (req, res) -> {
      // Drain the body first so trailers are populated.
      req.getInputStream().readAllBytes();
      seen.set(req.getTrailerMap());
      res.setStatus(200);
    };

    withRequest("""
        POST /trailers HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Transfer-Encoding: chunked\r
        \r
        5\r
        hello\r
        0\r
        X-Checksum: abc123\r
        \r
        """)
        .withHandler(handler)
        .expectResponseSubstring("HTTP/1.1 200 ");

    Map<String, List<String>> trailers = seen.get();
    assertNotNull(trailers, "Handler should have run and captured trailer map");
    assertEquals(trailers.get("x-checksum"), List.of("abc123"));
  }

  @Test
  public void chunked_request_trailers_over_header_limit_rejected() throws Exception {
    // Use case: A chunked request whose trailer section is larger than the request header limit is rejected with 431
    // and the connection is closed.
    String trailer = "X-Big: " + "a".repeat(2048) + "\r\n";
    withRequest("""
        POST /trailers HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Transfer-Encoding: chunked\r
        \r
        5\r
        hello\r
        0\r
        """ + trailer + "\r\n")
        .withMaxRequestHeaderSize(1024)
        .expectResponse("""
            HTTP/1.1 431 \r
            connection: close\r
            content-length: 0\r
            \r
            """);
  }

  @Test
  public void chunked_request_extensions_over_header_limit_rejected() throws Exception {
    // Use case: A chunked request whose chunk extensions are larger than the request header limit is rejected with 413,
    // since extensions are part of the body, and the connection is closed.
    String extension = ";name=" + "a".repeat(2048);
    withRequest("""
        POST /trailers HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Transfer-Encoding: chunked\r
        \r
        5""" + extension + """
        \r
        hello\r
        0\r
        \r
        """)
        .withMaxRequestHeaderSize(1024)
        .expectResponse("""
            HTTP/1.1 413 \r
            connection: close\r
            content-length: 0\r
            \r
            """);
  }
}
