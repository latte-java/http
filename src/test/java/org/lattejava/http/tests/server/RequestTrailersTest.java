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

  @Test
  public void chunked_request_extension_on_every_chunk_accepted() throws Exception {
    // Use case: A chunked request that carries a small extension on every chunk is accepted and the handler reads the
    // whole body, even when the extensions of all of its chunks add up to more than the request header limit.
    byte[] body = "These pretzels are making me thirsty. ".repeat(200).getBytes(StandardCharsets.US_ASCII);
    AtomicReference<byte[]> seen = new AtomicReference<>();
    HTTPHandler handler = (req, res) -> {
      seen.set(req.getInputStream().readAllBytes());
      res.setStatus(200);
    };

    withRequest("""
        POST /upload HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Transfer-Encoding: chunked\r
        \r
        """ + chunksWithExtension(body))
        .withHandler(handler)
        .withMaxRequestHeaderSize(1024)
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-length: 0\r
            \r
            """);

    assertEquals(seen.get(), body);
  }

  @Test
  public void chunked_request_extension_on_every_chunk_accepted_when_body_not_read() throws Exception {
    // Use case: When the handler doesn't read a chunked body that carries a small extension on every chunk, the server
    // discards the body and keeps the connection open, so a second request on the same connection is answered.
    byte[] body = "These pretzels are making me thirsty. ".repeat(200).getBytes(StandardCharsets.US_ASCII);
    String request = """
        POST /upload HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Transfer-Encoding: chunked\r
        \r
        """ + chunksWithExtension(body);
    String expectedResponse = """
        HTTP/1.1 200 \r
        connection: keep-alive\r
        content-length: 0\r
        \r
        """;

    var server = makeServer("http", (req, res) -> res.setStatus(200))
        .withMaxRequestHeaderSize(1024)
        .withSendDateHeader(false);
    try (HTTPServer ignore = server.start();
         Socket socket = makeClientSocket("http")) {
      socket.setSoTimeout((int) ClientTimeout.toMillis());

      // Send both requests up front so the second one is waiting behind the unread body of the first.
      socket.getOutputStream().write((request + request).getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();

      assertEquals(readResponseHead(socket.getInputStream()), expectedResponse, "First response");
      assertEquals(readResponseHead(socket.getInputStream()), expectedResponse, "Second response");
    }
  }

  @Test
  public void chunked_request_extensions_do_not_count_toward_trailer_limit() throws Exception {
    // Use case: Chunk extensions don't use up the limit on the trailer section. A request whose extensions and trailer
    // section each fit the request header limit is accepted when the two together don't, and the handler sees the
    // trailer.
    byte[] body = "These pretzels are making me thirsty. ".repeat(40).getBytes(StandardCharsets.US_ASCII);
    String checksum = "a".repeat(700);
    AtomicReference<Map<String, List<String>>> seen = new AtomicReference<>();
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      seen.set(req.getTrailerMap());
      res.setStatus(200);
    };

    // Replace the empty trailer section with one field.
    String chunks = chunksWithExtension(body);
    String chunkedBody = chunks.substring(0, chunks.length() - 2) + "X-Checksum: " + checksum + "\r\n\r\n";

    withRequest("""
        POST /upload HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        Transfer-Encoding: chunked\r
        \r
        """ + chunkedBody)
        .withHandler(handler)
        .withMaxRequestHeaderSize(1024)
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-length: 0\r
            \r
            """);

    assertEquals(seen.get(), Map.of("x-checksum", List.of(checksum)));
  }

  /**
   * Chunk-encodes the body with a small extension on every chunk.
   */
  private String chunksWithExtension(byte[] body) throws IOException {
    String extension = ";digest=" + "0123456789abcdef".repeat(4);
    return new String(chunkEncode(body, 256, extension), StandardCharsets.US_ASCII);
  }
}
