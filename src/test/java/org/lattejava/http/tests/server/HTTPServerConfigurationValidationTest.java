/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;

import java.time.Duration;

import org.lattejava.http.io.MultipartConfiguration;
import org.lattejava.http.io.MultipartFileUploadPolicy;
import org.lattejava.http.server.HTTPListenerConfiguration;
import org.lattejava.http.server.HTTPServer;
import org.lattejava.http.server.HTTPServerConfiguration;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

public class HTTPServerConfigurationValidationTest {
  @Test
  public void keepAliveTimeout_defaults_to_20_seconds() {
    assertEquals(new HTTPServerConfiguration().getKeepAliveTimeoutDuration(), Duration.ofSeconds(20));
  }

  @Test
  public void keepAliveTimeout_rejects_null() {
    expectThrows(NullPointerException.class, () -> new HTTPServerConfiguration().withKeepAliveTimeoutDuration(null));
  }

  @Test
  public void keepAliveTimeout_rejects_zero() {
    expectThrows(IllegalArgumentException.class, () -> new HTTPServerConfiguration().withKeepAliveTimeoutDuration(Duration.ZERO));
  }

  @Test
  public void keepAliveTimeout_round_trips() {
    assertEquals(new HTTPServerConfiguration().withKeepAliveTimeoutDuration(Duration.ofSeconds(30)).getKeepAliveTimeoutDuration(), Duration.ofSeconds(30));
  }

  @Test
  public void maxConnectionAge_defaults_to_null() {
    assertNull(new HTTPServerConfiguration().getMaxConnectionAgeDuration());
  }

  @Test
  public void maxConnectionAge_rejects_zero() {
    expectThrows(IllegalArgumentException.class, () -> new HTTPServerConfiguration().withMaxConnectionAgeDuration(Duration.ZERO));
  }

  @Test
  public void maxConnectionAge_round_trips() {
    assertEquals(new HTTPServerConfiguration().withMaxConnectionAgeDuration(Duration.ofMinutes(5)).getMaxConnectionAgeDuration(), Duration.ofMinutes(5));
  }

  @Test
  public void maxRequestsPerConnection_defaults_to_100_000() {
    assertEquals(new HTTPServerConfiguration().getMaxRequestsPerConnection(), 100_000);
  }

  @Test
  public void maxRequestsPerConnection_rejects_small_value() {
    expectThrows(IllegalArgumentException.class, () -> new HTTPServerConfiguration().withMaxRequestsPerConnection(9));
  }

  @Test
  public void maxRequestsPerConnection_round_trips() {
    assertEquals(new HTTPServerConfiguration().withMaxRequestsPerConnection(50_000).getMaxRequestsPerConnection(), 50_000);
  }

  @Test
  public void start_skips_validation_when_file_uploads_rejected() throws Exception {
    HTTPServer server = new HTTPServer()
        .withHandler((req, res) -> {})
        .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0))
        .withMaxRequestBodySize(Map.of("*", 1L * 1024 * 1024))
        .withMultipartConfiguration(new MultipartConfiguration()
            .withFileUploadPolicy(MultipartFileUploadPolicy.Reject)
            .withMaxFileSize(5 * 1024 * 1024));

    try (HTTPServer ignored = server.start()) {
      // Successful start.
    }
  }

  @Test
  public void start_skips_validation_when_maxFileSize_is_unlimited() throws Exception {
    HTTPServer server = new HTTPServer()
        .withHandler((req, res) -> {})
        .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0))
        .withMaxRequestBodySize(Map.of("*", -1L))
        .withMultipartConfiguration(new MultipartConfiguration()
            .withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
            .withMaxFileSize(5L * 1024 * 1024 * 1024));

    try (HTTPServer ignored = server.start()) {
      // Successful start.
    }
  }

  @Test
  public void start_succeeds_when_maxFileSize_within_effective_maxRequestBodySize() throws Exception {
    HTTPServer server = new HTTPServer()
        .withHandler((req, res) -> {})
        .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0))
        .withMaxRequestBodySize(Map.of("multipart/form-data", 10L * 1024 * 1024))
        .withMultipartConfiguration(new MultipartConfiguration()
            .withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
            .withMaxFileSize(5 * 1024 * 1024));

    try (HTTPServer ignored = server.start()) {
      // Successful start.
    }
  }

  @Test
  public void start_throws_when_maxFileSize_exceeds_effective_maxRequestBodySize() {
    HTTPServer server = new HTTPServer()
        .withHandler((req, res) -> {})
        .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0))
        .withMaxRequestBodySize(Map.of("multipart/form-data", 1L * 1024 * 1024))
        .withMultipartConfiguration(new MultipartConfiguration()
            .withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
            .withMaxFileSize(5 * 1024 * 1024));

    IllegalStateException ex = expectThrows(IllegalStateException.class, server::start);
    String message = ex.getMessage();
    assertTrue(message.contains("maxFileSize"), "Expected message to mention maxFileSize, got: " + message);
    assertTrue(message.contains("multipart/form-data"), "Expected message to mention multipart/form-data, got: " + message);
  }

  @Test
  public void start_uses_wildcard_when_no_exact_multipart_match() {
    HTTPServer server = new HTTPServer()
        .withHandler((req, res) -> {})
        .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0))
        .withMaxRequestBodySize(Map.of("*", 1L * 1024 * 1024))
        .withMultipartConfiguration(new MultipartConfiguration()
            .withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
            .withMaxFileSize(5 * 1024 * 1024));

    IllegalStateException ex = expectThrows(IllegalStateException.class, server::start);
    assertTrue(ex.getMessage().contains("maxFileSize"));
  }

  @Test
  public void start_skips_validation_when_exact_multipart_key_is_unlimited() throws Exception {
    // The exact "multipart/form-data" key is unlimited (-1); the wildcard "*" is finite.
    // Exact-key match wins over the wildcard fallback, so the validator must see -1 and skip the check
    // even though maxFileSize would exceed the wildcard cap.
    HTTPServer server = new HTTPServer()
        .withHandler((req, res) -> {})
        .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0))
        .withMaxRequestBodySize(Map.of("multipart/form-data", -1L, "*", 1L * 1024 * 1024))
        .withMultipartConfiguration(new MultipartConfiguration()
            .withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
            .withMaxFileSize(5L * 1024 * 1024));

    try (HTTPServer ignored = server.start()) {
      // Successful start — exact key overrides the more restrictive wildcard.
    }
  }

  @Test
  public void durations_reject_zero_and_negative() {
    // Use case: Every timeout and delay duration that must be positive rejects zero and negative values with an
    // IllegalArgumentException naming the setting.
    Map<String, Consumer<Duration>> setters = new LinkedHashMap<>();
    setters.put("client timeout", d -> new HTTPServerConfiguration().withInitialReadTimeout(d));
    setters.put("keep-alive timeout", d -> new HTTPServerConfiguration().withKeepAliveTimeoutDuration(d));
    setters.put("max connection age", d -> new HTTPServerConfiguration().withMaxConnectionAgeDuration(d));
    setters.put("processing timeout", d -> new HTTPServerConfiguration().withProcessingTimeoutDuration(d));
    setters.put("read throughput delay", d -> new HTTPServerConfiguration().withReadThroughputCalculationDelayDuration(d));
    setters.put("shutdown duration", d -> new HTTPServerConfiguration().withShutdownDuration(d));
    setters.put("write throughput delay", d -> new HTTPServerConfiguration().withWriteThroughputCalculationDelayDuration(d));

    setters.forEach((name, setter) -> {
      for (Duration invalid : List.of(Duration.ZERO, Duration.ofMillis(-1))) {
        var e = expectThrows(IllegalArgumentException.class, () -> setter.accept(invalid));
        assertTrue(e.getMessage().contains(name), "[" + name + "] message was: " + e.getMessage());
      }
    });
  }

  @Test
  public void durations_accept_smallest_positive_value() {
    // Use case: The smallest positive duration is accepted and stored for each timeout and delay setting.
    Duration min = Duration.ofMillis(1);
    var config = new HTTPServerConfiguration().withInitialReadTimeout(min)
                                              .withKeepAliveTimeoutDuration(min)
                                              .withMaxConnectionAgeDuration(min)
                                              .withProcessingTimeoutDuration(min)
                                              .withReadThroughputCalculationDelayDuration(min)
                                              .withShutdownDuration(min)
                                              .withWriteThroughputCalculationDelayDuration(min);
    assertEquals(config.getInitialReadTimeoutDuration(), min);
    assertEquals(config.getKeepAliveTimeoutDuration(), min);
    assertEquals(config.getMaxConnectionAgeDuration(), min);
    assertEquals(config.getProcessingTimeoutDuration(), min);
    assertEquals(config.getReadThroughputCalculationDelay(), min);
    assertEquals(config.getShutdownDuration(), min);
    assertEquals(config.getWriteThroughputCalculationDelay(), min);
  }

  @Test
  public void durations_reject_null() {
    // Use case: Every required duration rejects null, while the optional max connection age accepts null to clear it.
    List<Runnable> setters = List.of(
        () -> new HTTPServerConfiguration().withInitialReadTimeout(null),
        () -> new HTTPServerConfiguration().withKeepAliveTimeoutDuration(null),
        () -> new HTTPServerConfiguration().withProcessingTimeoutDuration(null),
        () -> new HTTPServerConfiguration().withReadThroughputCalculationDelayDuration(null),
        () -> new HTTPServerConfiguration().withShutdownDuration(null),
        () -> new HTTPServerConfiguration().withWriteThroughputCalculationDelayDuration(null));
    for (Runnable setter : setters) {
      expectThrows(NullPointerException.class, setter::run);
    }

    assertNull(new HTTPServerConfiguration().withMaxConnectionAgeDuration(Duration.ofSeconds(1))
                                            .withMaxConnectionAgeDuration(null)
                                            .getMaxConnectionAgeDuration());
  }

  @Test
  public void maxBytesToDrain_boundaries() {
    // Use case: The drain limit accepts values from its minimum through its maximum and rejects one past either end.
    var config = new HTTPServerConfiguration();
    assertEquals(config.withMaximumBytesToDrain(1024).getMaxBytesToDrain(), 1024);
    assertEquals(config.withMaximumBytesToDrain(256 * 1024 * 1024).getMaxBytesToDrain(), 256 * 1024 * 1024);

    expectThrows(IllegalArgumentException.class, () -> config.withMaximumBytesToDrain(1023));
    expectThrows(IllegalArgumentException.class, () -> config.withMaximumBytesToDrain(256 * 1024 * 1024 + 1));
    assertEquals(config.getMaxBytesToDrain(), 256 * 1024 * 1024);
  }

  @Test
  public void maxPendingSocketConnections_boundaries() {
    // Use case: The pending-connection backlog accepts its minimum and rejects the value just below it.
    var config = new HTTPServerConfiguration();
    assertEquals(config.withMaxPendingSocketConnections(25).getMaxPendingSocketConnections(), 25);

    var e = expectThrows(IllegalArgumentException.class, () -> config.withMaxPendingSocketConnections(24));
    assertTrue(e.getMessage().contains("pending socket connections"), e.getMessage());
    assertEquals(config.getMaxPendingSocketConnections(), 25);
  }

  @Test
  public void maxRequestBodySize_validation() {
    // Use case: The request body size map rejects a null map, null keys, null values, zero and negatives other than
    // the unlimited marker, and accepts the unlimited marker and the smallest positive size.
    var config = new HTTPServerConfiguration();
    expectThrows(NullPointerException.class, () -> config.withMaxRequestBodySize(null));

    Map<String, Long> nullKey = new HashMap<>();
    nullKey.put(null, 1024L);
    expectThrows(NullPointerException.class, () -> config.withMaxRequestBodySize(nullKey));

    Map<String, Long> nullValue = new HashMap<>();
    nullValue.put("application/json", null);
    expectThrows(NullPointerException.class, () -> config.withMaxRequestBodySize(nullValue));

    for (long invalid : new long[]{0, -2}) {
      var e = expectThrows(IllegalArgumentException.class, () -> config.withMaxRequestBodySize(Map.of("application/json", invalid)));
      assertTrue(e.getMessage().contains("[application/json]"), e.getMessage());
    }

    config.withMaxRequestBodySize(Map.of("application/json", -1L, "text/plain", 1L));
    assertEquals(config.getMaxRequestBodySize().get("application/json"), Long.valueOf(-1));
    assertEquals(config.getMaxRequestBodySize().get("text/plain"), Long.valueOf(1));
  }

  @Test
  public void maxRequestHeaderSize_boundaries() {
    // Use case: The request header size accepts the unlimited marker and the smallest positive size, and rejects zero
    // and other negatives.
    var config = new HTTPServerConfiguration();
    assertEquals(config.withMaxRequestHeaderSize(-1).getMaxRequestHeaderSize(), -1);
    assertEquals(config.withMaxRequestHeaderSize(1).getMaxRequestHeaderSize(), 1);
    expectThrows(IllegalArgumentException.class, () -> config.withMaxRequestHeaderSize(0));
    expectThrows(IllegalArgumentException.class, () -> config.withMaxRequestHeaderSize(-2));
  }

  @Test
  public void minimumThroughput_boundaries() {
    // Use case: The minimum read and write throughputs accept the floor and the disabled marker, and reject the value
    // just below the floor.
    var config = new HTTPServerConfiguration();
    assertEquals(config.withMinimumReadThroughput(512).getMinimumReadThroughput(), 512);
    assertEquals(config.withMinimumWriteThroughput(512).getMinimumWriteThroughput(), 512);
    assertEquals(config.withMinimumReadThroughput(-1).getMinimumReadThroughput(), -1);
    assertEquals(config.withMinimumWriteThroughput(-1).getMinimumWriteThroughput(), -1);

    var read = expectThrows(IllegalArgumentException.class, () -> config.withMinimumReadThroughput(511));
    assertTrue(read.getMessage().contains("read throughput"), read.getMessage());
    var write = expectThrows(IllegalArgumentException.class, () -> config.withMinimumWriteThroughput(511));
    assertTrue(write.getMessage().contains("write throughput"), write.getMessage());
  }

  @Test
  public void nullComponents() {
    // Use case: The handler, listeners, multipart configuration and other required components reject null, while the
    // optional instrumenter accepts null to turn instrumentation off.
    var config = new HTTPServerConfiguration();
    expectThrows(NullPointerException.class, () -> config.withHandler(null));
    expectThrows(NullPointerException.class, () -> config.withListener(null));
    expectThrows(NullPointerException.class, () -> config.withListeners((HTTPListenerConfiguration[]) null));
    expectThrows(NullPointerException.class, () -> config.withMultipartConfiguration(null));
    expectThrows(NullPointerException.class, () -> config.withBaseDir(null));
    expectThrows(NullPointerException.class, () -> config.withUnexpectedExceptionHandler(null));
    expectThrows(NullPointerException.class, () -> config.withHTTP1(null));
    expectThrows(NullPointerException.class, () -> config.withHTTP2(null));

    config.withInstrumenter(new ThreadSafeCountingInstrumenter()).withInstrumenter(null);
    assertNull(config.getInstrumenter());
  }

  @Test
  public void nullListenerArrayElement() {
    // Use case: A null element in the listener array is rejected, and the listeners before it have already been
    // added.
    var config = new HTTPServerConfiguration();
    var first = new HTTPListenerConfiguration(4242);
    expectThrows(NullPointerException.class, () -> config.withListeners(first, null));
    assertEquals(config.getListeners().size(), 1);
    assertSame(config.getListeners().get(0), first);
  }

  @Test
  public void requestBufferSize_boundaries() {
    // Use case: The request buffer size accepts the smallest positive size and rejects zero and negatives, including
    // the disabled marker the response buffer allows.
    var config = new HTTPServerConfiguration();
    assertEquals(config.withRequestBufferSize(1).getRequestBufferSize(), 1);
    expectThrows(IllegalArgumentException.class, () -> config.withRequestBufferSize(0));
    expectThrows(IllegalArgumentException.class, () -> config.withRequestBufferSize(-1));
  }

  @Test
  public void responseBufferSize_boundaries() {
    // Use case: The response buffer size accepts the disabled marker and the smallest positive size, and rejects zero
    // and other negatives.
    var config = new HTTPServerConfiguration();
    assertEquals(config.withResponseBufferSize(-1).getResponseBufferSize(), -1);
    assertEquals(config.withResponseBufferSize(1).getResponseBufferSize(), 1);
    expectThrows(IllegalArgumentException.class, () -> config.withResponseBufferSize(0));
    expectThrows(IllegalArgumentException.class, () -> config.withResponseBufferSize(-2));
  }
}
