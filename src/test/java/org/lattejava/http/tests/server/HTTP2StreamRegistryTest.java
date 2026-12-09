/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module org.testng;

import org.lattejava.http.server.internal.h2.*;

import static org.testng.Assert.*;

/**
 * The stream roster's seal, which a server shutdown uses to make its final GOAWAY true: once the roster has been found
 * empty, no stream may open behind it.
 */
public class HTTP2StreamRegistryTest {
  @Test
  public void seal_refuses_streams_once_roster_is_empty() {
    // Use case: Sealing an empty roster refuses every later stream and keeps its ID out of the last-stream-id a GOAWAY
    // reports, while the ID still counts as seen so the rest of its frames are ignored.
    // Spec: RFC 9113 §6.8.
    var registry = new HTTP2StreamRegistry(HTTP2Settings.defaults(), HTTP2Settings.defaults(), null);

    // A stream that opens and finishes before the seal is counted.
    var first = registry.lookup(1);
    assertTrue(first.open());
    registry.close(1);
    assertTrue(registry.sealIfEmpty());

    // A stream that arrives after the seal is refused.
    var late = registry.lookup(3);
    assertFalse(late.open());
    assertNull(registry.live(3));
    assertEquals(registry.highestOpenedStreamId(), 1);
    assertTrue(registry.isRefused(3));
    assertTrue(registry.liveStreams().isEmpty());

    // The seal holds.
    assertTrue(registry.sealIfEmpty());
  }

  @Test
  public void seal_waits_for_live_streams() {
    // Use case: A roster with a live stream is not sealed, so streams keep opening until the roster empties, and the
    // seal takes effect on the first check after that.
    var registry = new HTTP2StreamRegistry(HTTP2Settings.defaults(), HTTP2Settings.defaults(), null);

    // With one stream live, the seal is refused and another stream still opens.
    assertTrue(registry.lookup(1).open());
    assertFalse(registry.sealIfEmpty());
    assertTrue(registry.lookup(3).open());
    assertEquals(registry.highestOpenedStreamId(), 3);

    // One of the two finishing isn't enough.
    registry.close(1);
    assertFalse(registry.sealIfEmpty());

    // The roster seals once the last one is gone, however it left.
    registry.reset(3);
    assertTrue(registry.sealIfEmpty());
    assertFalse(registry.lookup(5).open());
  }
}
