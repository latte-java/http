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

  @Test(expectedExceptions = IllegalArgumentException.class)
  public void rejects_above_range_max_frame_size() {
    new HTTP2Configuration().withMaxFrameSize(16777216);
  }

  @Test(expectedExceptions = IllegalArgumentException.class)
  public void rejects_out_of_range_max_frame_size() {
    new HTTP2Configuration().withMaxFrameSize(1024);
  }

  @Test
  public void accepts_max_frame_size_at_range_bounds() {
    // Use case: The smallest and largest legal max frame sizes are accepted and stored.
    assertEquals(new HTTP2Configuration().withMaxFrameSize(16384).getMaxFrameSize(), 16384);
    assertEquals(new HTTP2Configuration().withMaxFrameSize(16777215).getMaxFrameSize(), 16777215);
  }

  @Test
  public void rejects_max_frame_size_just_below_range() {
    // Use case: A max frame size one below the legal minimum is rejected with a message naming the range.
    var e = expectThrows(IllegalArgumentException.class, () -> new HTTP2Configuration().withMaxFrameSize(16383));
    assertTrue(e.getMessage().contains("[16384, 16777215]"), e.getMessage());
  }

  @Test
  public void connection_window_size_boundary() {
    // Use case: The connection window accepts the protocol default as its minimum and rejects anything smaller.
    assertEquals(new HTTP2Configuration().withConnectionWindowSize(65_535).getConnectionWindowSize(), 65_535);
    var e = expectThrows(IllegalArgumentException.class, () -> new HTTP2Configuration().withConnectionWindowSize(65_534));
    assertTrue(e.getMessage().contains("connectionWindowSize"), e.getMessage());
  }

  @Test
  public void header_table_size_boundary() {
    // Use case: The header table size accepts zero and rejects a negative value.
    assertEquals(new HTTP2Configuration().withHeaderTableSize(0).getHeaderTableSize(), 0);
    var e = expectThrows(IllegalArgumentException.class, () -> new HTTP2Configuration().withHeaderTableSize(-1));
    assertTrue(e.getMessage().contains("header table size"), e.getMessage());
  }

  @Test
  public void initial_window_size_boundary() {
    // Use case: The initial window size accepts zero and rejects a negative value.
    assertEquals(new HTTP2Configuration().withInitialWindowSize(0).getInitialWindowSize(), 0);
    var e = expectThrows(IllegalArgumentException.class, () -> new HTTP2Configuration().withInitialWindowSize(-1));
    assertTrue(e.getMessage().contains("initial window size"), e.getMessage());
  }

  @Test
  public void max_concurrent_streams_boundary() {
    // Use case: The max concurrent streams setting accepts zero and rejects a negative value.
    assertEquals(new HTTP2Configuration().withMaxConcurrentStreams(0).getMaxConcurrentStreams(), 0);
    var e = expectThrows(IllegalArgumentException.class, () -> new HTTP2Configuration().withMaxConcurrentStreams(-1));
    assertTrue(e.getMessage().contains("max concurrent streams"), e.getMessage());
  }
}
