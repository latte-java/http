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
  private static final ConfigurationSetting<HTTP1Configuration, Integer> ChunkedBufferSize = new ConfigurationSetting<>(
      "chunkedBufferSize", HTTP1Configuration::withChunkedBufferSize, HTTP1Configuration::getChunkedBufferSize);

  private static final ConfigurationSetting<HTTP1Configuration, Integer> MaxRequestChunkSize = new ConfigurationSetting<>(
      "maxRequestChunkSize", HTTP1Configuration::withMaxRequestChunkSize, HTTP1Configuration::getMaxRequestChunkSize);

  private static final ConfigurationSetting<HTTP1Configuration, Integer> MaxResponseChunkSize = new ConfigurationSetting<>(
      "maxResponseChunkSize", HTTP1Configuration::withMaxResponseChunkSize, HTTP1Configuration::getMaxResponseChunkSize);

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
  public void chunked_buffer_size_minimum() {
    // Use case: The documented minimum chunked buffer size is accepted and anything smaller is rejected.
    assertEquals(new HTTP1Configuration().withChunkedBufferSize(1024).getChunkedBufferSize(), 1024);

    var e = expectThrows(IllegalArgumentException.class, () -> new HTTP1Configuration().withChunkedBufferSize(1023));
    assertEquals(e.getMessage(), "The chunked buffer size must be greater than or equal to 1024 bytes");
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

  @DataProvider
  public Object[][] acceptedValues() {
    return new Object[][]{
        // Setting, a value at the edge of its accepted range
        {ChunkedBufferSize, 1025},
        {MaxRequestChunkSize, 1},
        {MaxRequestChunkSize, 0x0FFFFFFF},
        {MaxResponseChunkSize, 128}
    };
  }

  @Test(dataProvider = "acceptedValues")
  public void accepts_value_at_range_boundary(ConfigurationSetting<HTTP1Configuration, ?> setting, Object value) {
    // Use case: A value on the edge of a setting's accepted range is accepted and stored.
    var config = new HTTP1Configuration();
    setting.set(config, value);
    assertEquals(setting.get(config), value);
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
    try (var ignore = makeServer("http", handler).withSendDateHeader(false).start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      assertEquals(sendAndReadUntilClose(socket, request), "HTTP/1.1 200 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      assertEquals(received.get(), body);
      assertNull(failure.get());
    }

    // Under a maximum smaller than the chunk the read fails.
    received.set(null);
    var server = makeServer("http", handler).withSendDateHeader(false)
                                            .withHTTP1(h1 -> h1.withMaxRequestChunkSize(body.length() - 1));
    try (var ignore = server.start();
         var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      assertEquals(sendAndReadUntilClose(socket, request), "HTTP/1.1 400 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      assertNull(received.get());
      assertEquals(failure.get().getClass(), ChunkException.class);
      assertEquals(failure.get().getMessage(), "Chunk size [32] exceeds the configured maximum of [31] bytes.");
    }
  }

  @DataProvider
  public Object[][] rejectedValues() {
    String requestChunkSize = "The maximum request chunk size must be between 1 and [" + 0x0FFFFFFF + "] (~256 Megabytes).";
    return new Object[][]{
        // Setting, a value just outside its accepted range, expected message
        {ChunkedBufferSize, 1023, "The chunked buffer size must be greater than or equal to 1024 bytes"},
        {MaxRequestChunkSize, 0, requestChunkSize},
        {MaxRequestChunkSize, 0x0FFFFFFF + 1, requestChunkSize},
        {MaxResponseChunkSize, 127, "The maximum chunk size must be greater than or equal to 128."}
    };
  }

  @Test(dataProvider = "rejectedValues")
  public void rejects_value_outside_range(ConfigurationSetting<HTTP1Configuration, ?> setting, Object value,
                                          String expectedMessage) {
    // Use case: A value just outside a setting's accepted range is rejected with an IllegalArgumentException that
    // explains the range, and the setting keeps its previous value.
    var config = new HTTP1Configuration();
    Object before = setting.get(config);

    var e = expectThrows(IllegalArgumentException.class, () -> setting.set(config, value));
    assertEquals(e.getMessage(), expectedMessage);
    assertEquals(setting.get(config), before);
  }
}
