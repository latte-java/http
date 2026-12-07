/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;

import org.lattejava.http.server.internal.HTTPBuffers;
import org.testng.annotations.Test;

import static org.testng.Assert.*;

/**
 * Covers the sizing rules of {@link HTTPBuffers}: the optional response buffer and the RFC 9113 frame-size ceiling.
 */
public class HTTPBuffersTest {
  private static final int MAX_FRAME_SIZE = 16_777_215;

  @Test
  public void frameReadCapacityCeiling() {
    // Use case: The frame read buffer grows to exactly the RFC 9113 maximum frame size and rejects anything larger.
    var buffers = new HTTPBuffers(new HTTPServerConfiguration());
    assertEquals(buffers.frameReadBuffer().length, 16_384);

    buffers.ensureFrameReadCapacity(MAX_FRAME_SIZE);
    assertEquals(buffers.frameReadBuffer().length, MAX_FRAME_SIZE);

    var e = expectThrows(IllegalArgumentException.class, () -> buffers.ensureFrameReadCapacity(MAX_FRAME_SIZE + 1));
    assertEquals(e.getMessage(), "Frame size [16777216] exceeds RFC 9113 ceiling of [16777215]");
    assertEquals(buffers.frameReadBuffer().length, MAX_FRAME_SIZE);
  }

  @Test
  public void frameWriteCapacityCeiling() {
    // Use case: The frame write buffer grows to the maximum frame payload plus the frame header and rejects a payload
    // larger than the RFC 9113 maximum.
    var buffers = new HTTPBuffers(new HTTPServerConfiguration());
    assertEquals(buffers.frameWriteBuffer().length, 9 + 16_384);

    buffers.ensureFrameWriteCapacity(MAX_FRAME_SIZE);
    assertEquals(buffers.frameWriteBuffer().length, 9 + MAX_FRAME_SIZE);

    var e = expectThrows(IllegalArgumentException.class, () -> buffers.ensureFrameWriteCapacity(MAX_FRAME_SIZE + 1));
    assertEquals(e.getMessage(), "Frame size [16777216] exceeds RFC 9113 ceiling of [16777215]");
  }

  @Test
  public void frameCapacityNeverShrinks() {
    // Use case: Asking for less capacity than the buffers already have keeps the existing, larger buffers.
    var buffers = new HTTPBuffers(new HTTPServerConfiguration());
    buffers.ensureFrameReadCapacity(32_768);
    buffers.ensureFrameWriteCapacity(32_768);
    byte[] read = buffers.frameReadBuffer();
    byte[] write = buffers.frameWriteBuffer();

    buffers.ensureFrameReadCapacity(1_024);
    buffers.ensureFrameWriteCapacity(1_024);
    assertSame(buffers.frameReadBuffer(), read);
    assertSame(buffers.frameWriteBuffer(), write);
  }

  @Test
  public void responseBufferDisabled() {
    // Use case: Configuring the response buffer size as disabled leaves no response buffer, while the request buffer
    // still uses its configured size.
    var buffers = new HTTPBuffers(new HTTPServerConfiguration().withResponseBufferSize(-1).withRequestBufferSize(1_024));
    assertNull(buffers.responseBuffer());
    assertEquals(buffers.requestBuffer().length, 1_024);
  }

  @Test
  public void responseBufferSized() {
    // Use case: A positive response buffer size allocates a response buffer of exactly that size.
    var buffers = new HTTPBuffers(new HTTPServerConfiguration().withResponseBufferSize(2_048));
    assertEquals(buffers.responseBuffer().length, 2_048);
  }
}
