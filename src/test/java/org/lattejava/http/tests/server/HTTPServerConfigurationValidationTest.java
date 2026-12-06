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
import org.testng.annotations.DataProvider;
import org.testng.annotations.Test;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertNull;
import static org.testng.Assert.assertSame;
import static org.testng.Assert.assertTrue;
import static org.testng.Assert.expectThrows;

public class HTTPServerConfigurationValidationTest {
  private static final ConfigurationSetting<HTTPServerConfiguration, Duration> InitialReadTimeout = new ConfigurationSetting<>("initialReadTimeout",
      HTTPServerConfiguration::withInitialReadTimeout, HTTPServerConfiguration::getInitialReadTimeoutDuration);

  private static final ConfigurationSetting<HTTPServerConfiguration, Duration> KeepAliveTimeout = new ConfigurationSetting<>("keepAliveTimeout",
      HTTPServerConfiguration::withKeepAliveTimeoutDuration, HTTPServerConfiguration::getKeepAliveTimeoutDuration);

  private static final ConfigurationSetting<HTTPServerConfiguration, Duration> MaxConnectionAge = new ConfigurationSetting<>("maxConnectionAge",
      HTTPServerConfiguration::withMaxConnectionAgeDuration, HTTPServerConfiguration::getMaxConnectionAgeDuration);

  private static final ConfigurationSetting<HTTPServerConfiguration, Integer> MaxPendingSocketConnections = new ConfigurationSetting<>("maxPendingSocketConnections",
      HTTPServerConfiguration::withMaxPendingSocketConnections, HTTPServerConfiguration::getMaxPendingSocketConnections);

  private static final ConfigurationSetting<HTTPServerConfiguration, Map<String, Long>> MaxRequestBodySize = new ConfigurationSetting<>("maxRequestBodySize",
      HTTPServerConfiguration::withMaxRequestBodySize, HTTPServerConfiguration::getMaxRequestBodySize);

  private static final ConfigurationSetting<HTTPServerConfiguration, Integer> MaxRequestHeaderSize = new ConfigurationSetting<>("maxRequestHeaderSize",
      HTTPServerConfiguration::withMaxRequestHeaderSize, HTTPServerConfiguration::getMaxRequestHeaderSize);

  private static final ConfigurationSetting<HTTPServerConfiguration, Integer> MaximumBytesToDrain = new ConfigurationSetting<>("maximumBytesToDrain",
      HTTPServerConfiguration::withMaximumBytesToDrain, HTTPServerConfiguration::getMaxBytesToDrain);

  private static final ConfigurationSetting<HTTPServerConfiguration, Long> MinimumReadThroughput = new ConfigurationSetting<>("minimumReadThroughput",
      HTTPServerConfiguration::withMinimumReadThroughput, HTTPServerConfiguration::getMinimumReadThroughput);

  private static final ConfigurationSetting<HTTPServerConfiguration, Long> MinimumWriteThroughput = new ConfigurationSetting<>("minimumWriteThroughput",
      HTTPServerConfiguration::withMinimumWriteThroughput, HTTPServerConfiguration::getMinimumWriteThroughput);

  private static final ConfigurationSetting<HTTPServerConfiguration, Duration> ProcessingTimeout = new ConfigurationSetting<>("processingTimeout",
      HTTPServerConfiguration::withProcessingTimeoutDuration, HTTPServerConfiguration::getProcessingTimeoutDuration);

  private static final ConfigurationSetting<HTTPServerConfiguration, Duration> ReadThroughputCalculationDelay = new ConfigurationSetting<>("readThroughputCalculationDelay",
      HTTPServerConfiguration::withReadThroughputCalculationDelayDuration, HTTPServerConfiguration::getReadThroughputCalculationDelay);

  private static final ConfigurationSetting<HTTPServerConfiguration, Integer> RequestBufferSize = new ConfigurationSetting<>("requestBufferSize",
      HTTPServerConfiguration::withRequestBufferSize, HTTPServerConfiguration::getRequestBufferSize);

  private static final ConfigurationSetting<HTTPServerConfiguration, Integer> ResponseBufferSize = new ConfigurationSetting<>("responseBufferSize",
      HTTPServerConfiguration::withResponseBufferSize, HTTPServerConfiguration::getResponseBufferSize);

  private static final ConfigurationSetting<HTTPServerConfiguration, Duration> ShutdownDuration = new ConfigurationSetting<>("shutdownDuration",
      HTTPServerConfiguration::withShutdownDuration, HTTPServerConfiguration::getShutdownDuration);

  private static final ConfigurationSetting<HTTPServerConfiguration, Duration> WriteThroughputCalculationDelay = new ConfigurationSetting<>("writeThroughputCalculationDelay",
      HTTPServerConfiguration::withWriteThroughputCalculationDelayDuration, HTTPServerConfiguration::getWriteThroughputCalculationDelay);

  @Test
  public void contextPath_rejects_null() {
    // Use case: A null context path is rejected when it is configured, on both the configuration and the server.
    var e = expectThrows(NullPointerException.class, () -> new HTTPServerConfiguration().withContextPath(null));
    assertEquals(e.getMessage(), "You cannot set the context path to null");
    expectThrows(NullPointerException.class, () -> new HTTPServer().withContextPath(null));
    assertEquals(new HTTPServerConfiguration().withContextPath("/app").getContextPath(), "/app");
  }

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

  @DataProvider
  public Object[][] acceptedValues() {
    Duration smallest = Duration.ofMillis(1);
    return new Object[][]{
        // Setting, a value at the edge of its accepted range
        {InitialReadTimeout, smallest},
        {KeepAliveTimeout, smallest},
        {MaxConnectionAge, smallest},
        {ProcessingTimeout, smallest},
        {ReadThroughputCalculationDelay, smallest},
        {ShutdownDuration, smallest},
        {WriteThroughputCalculationDelay, smallest},
        {MaximumBytesToDrain, 1024},
        {MaximumBytesToDrain, 256 * 1024 * 1024},
        {MaxPendingSocketConnections, 25},
        {MaxRequestHeaderSize, -1},
        {MaxRequestHeaderSize, 1},
        {MinimumReadThroughput, 512L},
        {MinimumReadThroughput, -1L},
        {MinimumWriteThroughput, 512L},
        {MinimumWriteThroughput, -1L},
        {RequestBufferSize, 1},
        {ResponseBufferSize, -1},
        {ResponseBufferSize, 1}
    };
  }

  @Test(dataProvider = "acceptedValues")
  public void accepts_value_at_range_boundary(ConfigurationSetting<HTTPServerConfiguration, ?> setting, Object value) {
    // Use case: A value on the edge of a setting's accepted range, or its disabled marker, is accepted and stored.
    var config = new HTTPServerConfiguration();
    setting.set(config, value);
    assertEquals(setting.get(config), value);
  }

  @Test
  public void instrumenter_accepts_null() {
    // Use case: Setting the optional instrumenter back to null turns instrumentation off.
    var config = new HTTPServerConfiguration().withInstrumenter(new ThreadSafeCountingInstrumenter())
                                              .withInstrumenter(null);
    assertNull(config.getInstrumenter());
  }

  @Test
  public void maxConnectionAge_accepts_null() {
    // Use case: Setting the optional max connection age back to null clears a previously configured limit.
    var config = new HTTPServerConfiguration().withMaxConnectionAgeDuration(Duration.ofSeconds(1))
                                              .withMaxConnectionAgeDuration(null);
    assertNull(config.getMaxConnectionAgeDuration());
  }

  @Test
  public void maxRequestBodySize_accepts_unlimited_and_smallest_size() {
    // Use case: The request body size map accepts the unlimited marker and the smallest positive size per content type.
    var config = new HTTPServerConfiguration().withMaxRequestBodySize(Map.of("application/json", -1L, "text/plain", 1L));
    assertEquals(config.getMaxRequestBodySize().get("application/json"), Long.valueOf(-1));
    assertEquals(config.getMaxRequestBodySize().get("text/plain"), Long.valueOf(1));
  }

  @DataProvider
  public Object[][] nullArguments() {
    Map<String, Long> nullKey = new HashMap<>();
    nullKey.put(null, 1024L);
    Map<String, Long> nullValue = new HashMap<>();
    nullValue.put("application/json", null);

    return new Object[][]{
        // Setter, the call that passes null, expected message
        {"withBaseDir", call(c -> c.withBaseDir(null)), "You cannot set the base dir to null"},
        {"withHTTP1", call(c -> c.withHTTP1(null)), "You cannot pass a null HTTP/1 configuration consumer"},
        {"withHTTP2", call(c -> c.withHTTP2(null)), "You cannot pass a null HTTP/2 configuration consumer"},
        {"withHandler", call(c -> c.withHandler(null)), "You cannot set the handler to null"},
        {"withInitialReadTimeout", call(c -> c.withInitialReadTimeout(null)), "You cannot set the client read timeout duration to null"},
        {"withKeepAliveTimeoutDuration", call(c -> c.withKeepAliveTimeoutDuration(null)), "You cannot set the keep-alive timeout duration to null"},
        {"withListener", call(c -> c.withListener(null)), "You cannot add a null HTTPListenerConfiguration"},
        {"withListeners", call(c -> c.withListeners((HTTPListenerConfiguration[]) null)), "You cannot add a null array of HTTPListenerConfigurations"},
        {"withMaxRequestBodySize", call(c -> c.withMaxRequestBodySize(null)), "You cannot set the maximum request body size map to null"},
        {"withMaxRequestBodySize, null content type", call(c -> c.withMaxRequestBodySize(nullKey)), "You cannot specify a null value for content type"},
        {"withMaxRequestBodySize, null size", call(c -> c.withMaxRequestBodySize(nullValue)), "You may not specify a null value for the maximum request body size"},
        {"withMultipartConfiguration", call(c -> c.withMultipartConfiguration(null)), "You cannot set the multipart stream configuration to null"},
        {"withProcessingTimeoutDuration", call(c -> c.withProcessingTimeoutDuration(null)), "You cannot set the processing timeout duration to null"},
        {"withReadThroughputCalculationDelayDuration", call(c -> c.withReadThroughputCalculationDelayDuration(null)), "You cannot set the read throughput delay duration to null"},
        {"withShutdownDuration", call(c -> c.withShutdownDuration(null)), "You cannot set the shutdown duration to null"},
        {"withUnexpectedExceptionHandler", call(c -> c.withUnexpectedExceptionHandler(null)), "You cannot set the unexpected exception handler to null"},
        {"withWriteThroughputCalculationDelayDuration", call(c -> c.withWriteThroughputCalculationDelayDuration(null)), "You cannot set the write throughput delay duration to null"}
    };
  }

  @Test(dataProvider = "nullArguments")
  public void rejects_null(String setter, Consumer<HTTPServerConfiguration> call, String expectedMessage) {
    // Use case: A required setting rejects null with a NullPointerException that names the setting.
    var e = expectThrows(NullPointerException.class, () -> call.accept(new HTTPServerConfiguration()));
    assertEquals(e.getMessage(), expectedMessage);
  }

  @Test
  public void rejects_null_listener_array_element() {
    // Use case: A null element in the listener array is rejected, and the listeners before it have already been
    // added.
    var config = new HTTPServerConfiguration();
    var first = new HTTPListenerConfiguration(4242);
    var e = expectThrows(NullPointerException.class, () -> config.withListeners(first, null));
    assertEquals(e.getMessage(), "You cannot add a null HTTPListenerConfiguration");
    assertEquals(config.getListeners().size(), 1);
    assertSame(config.getListeners().get(0), first);
  }

  @DataProvider
  public Object[][] rejectedValues() {
    Duration negative = Duration.ofMillis(-1);
    String drain = "The maximum bytes to drain must be greater than or equal to 1024 and less than or equal to 268,435,456 (256 Megabytes)";
    String headerSize = "The maximum request header size must be greater than 0. Set to -1 to disable this limitation.";
    String bodySize = "The maximum request body size must be greater than 0 for [application/json]. Set to -1 to disable this limitation.";
    String responseBuffer = "The response buffer size must be greater than 0. Set to -1 to disable buffering completely.";
    return new Object[][]{
        // Setting, a value just outside its accepted range, expected message
        {InitialReadTimeout, Duration.ZERO, "The client timeout duration must be greater than 0"},
        {InitialReadTimeout, negative, "The client timeout duration must be greater than 0"},
        {KeepAliveTimeout, Duration.ZERO, "The keep-alive timeout duration must be greater than 0"},
        {KeepAliveTimeout, negative, "The keep-alive timeout duration must be greater than 0"},
        {MaxConnectionAge, Duration.ZERO, "The max connection age duration must be greater than 0"},
        {MaxConnectionAge, negative, "The max connection age duration must be greater than 0"},
        {ProcessingTimeout, Duration.ZERO, "The processing timeout duration must be greater than 0"},
        {ProcessingTimeout, negative, "The processing timeout duration must be greater than 0"},
        {ReadThroughputCalculationDelay, Duration.ZERO, "The read throughput delay duration must be greater than 0"},
        {ReadThroughputCalculationDelay, negative, "The read throughput delay duration must be greater than 0"},
        {ShutdownDuration, Duration.ZERO, "The shutdown duration must be greater than 0"},
        {ShutdownDuration, negative, "The shutdown duration must be greater than 0"},
        {WriteThroughputCalculationDelay, Duration.ZERO, "The write throughput delay duration must be greater than 0"},
        {WriteThroughputCalculationDelay, negative, "The write throughput delay duration must be greater than 0"},
        {MaximumBytesToDrain, 1023, drain},
        {MaximumBytesToDrain, 256 * 1024 * 1024 + 1, drain},
        {MaxPendingSocketConnections, 24, "The minimum pending socket connections must be greater than or equal to 25"},
        {MaxRequestBodySize, Map.of("application/json", 0L), bodySize},
        {MaxRequestBodySize, Map.of("application/json", -2L), bodySize},
        {MaxRequestHeaderSize, 0, headerSize},
        {MaxRequestHeaderSize, -2, headerSize},
        {MinimumReadThroughput, 511L, "The minimum bytes per second must be greater than 512. Note that the theoretical maximum transmission speed of a 28.8k is 28,800 bits /second, or 3,600 bytes /second. Maybe consider requiring the read throughput to be faster than a 28.8k modem. Set this to -1 to disable this check."},
        {MinimumWriteThroughput, 511L, "The minimum bytes per second must be greater than 512. Note that the theoretical maximum transmission speed of a 28.8k is 28,800 bits /second, or 3,600 bytes /second. Maybe consider requiring the write throughput to be faster than a 28.8k modem. Set this to -1 to disable this check."},
        {RequestBufferSize, 0, "The request buffer size must be greater than 0"},
        {RequestBufferSize, -1, "The request buffer size must be greater than 0"},
        {ResponseBufferSize, 0, responseBuffer},
        {ResponseBufferSize, -2, responseBuffer}
    };
  }

  @Test(dataProvider = "rejectedValues")
  public void rejects_value_outside_range(ConfigurationSetting<HTTPServerConfiguration, ?> setting, Object value, String expectedMessage) {
    // Use case: A value just outside a setting's accepted range is rejected with an IllegalArgumentException that
    // explains the range, and the setting keeps its previous value.
    var config = new HTTPServerConfiguration();
    Object before = setting.get(config);

    var e = expectThrows(IllegalArgumentException.class, () -> setting.set(config, value));
    assertEquals(e.getMessage(), expectedMessage);
    assertEquals(setting.get(config), before);
  }

  private static Consumer<HTTPServerConfiguration> call(Consumer<HTTPServerConfiguration> call) {
    return call;
  }
}
