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

public class HTTP2ConfigurationTest {
  private static final ConfigurationSetting<HTTP2Configuration, Integer> ConnectionWindowSize = new ConfigurationSetting<>(
      "connectionWindowSize", HTTP2Configuration::withConnectionWindowSize, HTTP2Configuration::getConnectionWindowSize);

  private static final ConfigurationSetting<HTTP2Configuration, Integer> HeaderTableSize = new ConfigurationSetting<>(
      "headerTableSize", HTTP2Configuration::withHeaderTableSize, HTTP2Configuration::getHeaderTableSize);

  private static final ConfigurationSetting<HTTP2Configuration, Integer> InitialWindowSize = new ConfigurationSetting<>(
      "initialWindowSize", HTTP2Configuration::withInitialWindowSize, HTTP2Configuration::getInitialWindowSize);

  private static final ConfigurationSetting<HTTP2Configuration, Integer> MaxConcurrentStreams = new ConfigurationSetting<>(
      "maxConcurrentStreams", HTTP2Configuration::withMaxConcurrentStreams, HTTP2Configuration::getMaxConcurrentStreams);

  private static final ConfigurationSetting<HTTP2Configuration, Integer> MaxFrameSize = new ConfigurationSetting<>(
      "maxFrameSize", HTTP2Configuration::withMaxFrameSize, HTTP2Configuration::getMaxFrameSize);

  @Test
  public void builder_round_trips() {
    var c = new HTTP2Configuration()
        .withHandlerReadTimeout(Duration.ofSeconds(2))
        .withHeaderTableSize(8192)
        .withInitialWindowSize(1048576)
        .withMaxConcurrentStreams(50)
        .withMaxFrameSize(32768)
        .withRateLimits(rl -> rl.withPingMax(20));
    assertEquals(c.getHandlerReadTimeout(), Duration.ofSeconds(2));
    assertEquals(c.getHeaderTableSize(), 8192);
    assertEquals(c.getInitialWindowSize(), 1048576);
    assertEquals(c.getMaxConcurrentStreams(), 50);
    assertEquals(c.getMaxFrameSize(), 32768);
    assertEquals(c.getRateLimits().getPingMax(), 20);
  }

  @Test
  public void defaults_match_rfc() {
    var c = new HTTP2Configuration();
    assertEquals(c.getHeaderTableSize(), 4096);
    assertEquals(c.getInitialWindowSize(), 65535);
    assertEquals(c.getMaxConcurrentStreams(), 100);
    assertEquals(c.getMaxFrameSize(), 16384);
    assertEquals(c.getHandlerReadTimeout(), Duration.ofSeconds(10));
    assertNotNull(c.getRateLimits());
  }

  @DataProvider
  public Object[][] acceptedValues() {
    return new Object[][]{
        // Setting, a value at the edge of its accepted range
        {ConnectionWindowSize, 65_535},
        {HeaderTableSize, 0},
        {InitialWindowSize, 0},
        {MaxConcurrentStreams, 0},
        {MaxFrameSize, 16_384},
        {MaxFrameSize, 16_777_215}
    };
  }

  @Test(dataProvider = "acceptedValues")
  public void accepts_value_at_range_boundary(ConfigurationSetting<HTTP2Configuration, ?> setting, Object value) {
    // Use case: A value on the edge of a setting's accepted range is accepted and stored.
    var config = new HTTP2Configuration();
    setting.set(config, value);
    assertEquals(setting.get(config), value);
  }

  @DataProvider
  public Object[][] nullArguments() {
    return new Object[][]{
        // Setter, the call that passes null, expected message
        {"withHandlerReadTimeout", (Consumer<HTTP2Configuration>) c -> c.withHandlerReadTimeout(null), "You cannot set the HTTP/2 handler read timeout to null"},
        {"withRateLimits", (Consumer<HTTP2Configuration>) c -> c.withRateLimits(null), "You cannot pass a null HTTP/2 rate limits consumer"}
    };
  }

  @Test(dataProvider = "nullArguments")
  public void rejects_null(String setter, Consumer<HTTP2Configuration> call, String expectedMessage) {
    // Use case: A required setting rejects null with a NullPointerException that names the setting.
    var e = expectThrows(NullPointerException.class, () -> call.accept(new HTTP2Configuration()));
    assertEquals(e.getMessage(), expectedMessage);
  }

  @DataProvider
  public Object[][] rejectedValues() {
    return new Object[][]{
        // Setting, a value just outside its accepted range, expected message
        {ConnectionWindowSize, 65_534, "connectionWindowSize must be in [65535, 2147483647]. The protocol cannot shrink the connection window below its initial default. Got [65534]"},
        {HeaderTableSize, -1, "The HTTP/2 header table size must not be negative. Got [-1]"},
        {InitialWindowSize, -1, "The HTTP/2 initial window size must not be negative. Got [-1]"},
        {MaxConcurrentStreams, -1, "The HTTP/2 max concurrent streams must not be negative. Got [-1]"},
        {MaxFrameSize, 16_383, "The HTTP/2 max frame size [16383] must be in the range [16384, 16777215]."},
        {MaxFrameSize, 16_777_216, "The HTTP/2 max frame size [16777216] must be in the range [16384, 16777215]."}
    };
  }

  @Test(dataProvider = "rejectedValues")
  public void rejects_value_outside_range(ConfigurationSetting<HTTP2Configuration, ?> setting, Object value,
                                          String expectedMessage) {
    // Use case: A value just outside a setting's accepted range is rejected with an IllegalArgumentException that
    // explains the range, and the setting keeps its previous value.
    var config = new HTTP2Configuration();
    Object before = setting.get(config);

    var e = expectThrows(IllegalArgumentException.class, () -> setting.set(config, value));
    assertEquals(e.getMessage(), expectedMessage);
    assertEquals(setting.get(config), before);
  }
}
