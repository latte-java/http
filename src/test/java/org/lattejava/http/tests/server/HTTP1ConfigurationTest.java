/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import static org.testng.Assert.*;

public class HTTP1ConfigurationTest extends BaseTest {
  @Test
  public void builder_round_trips() {
    var c = new HTTP1Configuration()
        .withChunkedBufferSize(8 * 1024)
        .withMaxRequestChunkSize(2 * 1024 * 1024)
        .withMaxResponseChunkSize(32 * 1024);
    assertEquals(c.getChunkedBufferSize(), 8 * 1024);
    assertEquals(c.getMaxRequestChunkSize(), 2 * 1024 * 1024);
    assertEquals(c.getMaxResponseChunkSize(), 32 * 1024);
  }

  @Test
  public void defaults_are_populated() {
    var c = new HTTP1Configuration();
    assertEquals(c.getChunkedBufferSize(), 4 * 1024);
    assertEquals(c.getMaxRequestChunkSize(), 1024 * 1024);
    assertEquals(c.getMaxResponseChunkSize(), 16 * 1024);
    assertNotNull(c.getExpectValidator());
  }

  @Test(expectedExceptions = NullPointerException.class)
  public void rejects_null_expect_validator() {
    new HTTP1Configuration().withExpectValidator(null);
  }

  @Test
  public void chunked_buffer_size_range() {
    // Use case: Chunked buffer sizes above the minimum are accepted and sizes below it are rejected with an
    // IllegalArgumentException.
    assertEquals(new HTTP1Configuration().withChunkedBufferSize(1025).getChunkedBufferSize(), 1025);

    var e = expectThrows(IllegalArgumentException.class, () -> new HTTP1Configuration().withChunkedBufferSize(1023));
    assertEquals(e.getMessage(), "The chunked buffer size must be greater than or equal to 1024 bytes");
  }

  @Test
  public void max_request_chunk_size_changes_server_behavior() throws Exception {
    // Use case: A request chunk larger than the configured maximum request chunk size fails the body read in the
    // handler, while the same request succeeds under the default maximum.
    var failure = new AtomicReference<Throwable>();
    var received = new AtomicReference<String>();
    HTTPHandler handler = (req, res) -> {
      try {
        received.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        res.setStatus(200);
      } catch (Throwable t) {
        failure.set(t);
        res.setStatus(400);
      }
    };
    String body = "x".repeat(32);
    String request = "POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
        + Integer.toHexString(body.length()) + "\r\n" + body + "\r\n0\r\n\r\n";

    // Under the default maximum the chunk is read intact.
    try (var ignore = makeServer("http", handler).start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertTrue(response.startsWith("HTTP/1.1 200 "), response);
      assertEquals(received.get(), body);
      assertNull(failure.get());
    }

    // Under a maximum smaller than the chunk the read fails.
    received.set(null);
    var server = makeServer("http", handler).withHTTP1(h1 -> h1.withMaxRequestChunkSize(body.length() - 1));
    try (var ignore = server.start();
         var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertTrue(response.startsWith("HTTP/1.1 400 "), response);
      assertNull(received.get());
      assertTrue(failure.get() instanceof ChunkException, String.valueOf(failure.get()));
    }
  }

  @Test
  public void max_request_chunk_size_range() {
    // Use case: Maximum request chunk sizes from the minimum through the maximum are accepted, and one past either end
    // is rejected with an IllegalArgumentException.
    assertEquals(new HTTP1Configuration().withMaxRequestChunkSize(1).getMaxRequestChunkSize(), 1);
    assertEquals(new HTTP1Configuration().withMaxRequestChunkSize(0x0FFFFFFF).getMaxRequestChunkSize(), 0x0FFFFFFF);

    String message = "The maximum request chunk size must be between 1 and [" + 0x0FFFFFFF + "] (~256 Megabytes).";
    var below = expectThrows(IllegalArgumentException.class, () -> new HTTP1Configuration().withMaxRequestChunkSize(0));
    assertEquals(below.getMessage(), message);
    var above = expectThrows(IllegalArgumentException.class,
        () -> new HTTP1Configuration().withMaxRequestChunkSize(0x0FFFFFFF + 1));
    assertEquals(above.getMessage(), message);
  }

  @Test
  public void max_response_chunk_size_range() {
    // Use case: The minimum maximum response chunk size is accepted and one below it is rejected with an
    // IllegalArgumentException.
    assertEquals(new HTTP1Configuration().withMaxResponseChunkSize(128).getMaxResponseChunkSize(), 128);

    var e = expectThrows(IllegalArgumentException.class, () -> new HTTP1Configuration().withMaxResponseChunkSize(127));
    assertEquals(e.getMessage(), "The maximum chunk size must be greater than or equal to 128.");
  }

}
