/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;

import java.time.Duration;

import org.testng.annotations.Test;

import static org.testng.Assert.*;

/**
 * Pins what the HTTP/2 path does when a request handler throws an unexpected exception. Unlike HTTP/1.1, which answers
 * with a 500 and closes the connection, HTTP/2 resets only the affected stream and keeps the connection open.
 */
public class HTTP2HandlerExceptionTest extends BaseHTTP2RawTest {
  private static final byte[] MINIMAL_HPACK_GET = {
      (byte) 0x82,                          // :method: GET
      (byte) 0x84,                          // :path: /
      (byte) 0x86,                          // :scheme: http
      // :authority: localhost (literal with indexing, name from static table index 1)
      (byte) 0x41, 0x09,
      'l', 'o', 'c', 'a', 'l', 'h', 'o', 's', 't'
  };

  @Test
  public void handlerExceptionResetsOnlyTheStream() throws Exception {
    // Use case: A handler that throws on HTTP/2 gets its stream reset with INTERNAL_ERROR, the configured
    // unexpected-exception handler is not consulted, and the same connection still serves the next stream.
    var calls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      if (calls.incrementAndGet() == 1) {
        throw new IllegalStateException("Bad state");
      }
      res.setStatus(200);
    };

    var exceptionHandlerCalled = new AtomicBoolean();
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    try (var server = new HTTPServer().withHandler(handler)
                                      .withUnexpectedExceptionHandler(_ -> exceptionHandlerCalled.set(true))
                                      .withProcessingTimeoutDuration(Duration.ofSeconds(10))
                                      .withListener(listener)
                                      .start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // The first stream's handler throws.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1, 0x4 | 0x1, 1); // HEADERS, END_HEADERS | END_STREAM
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      assertEquals(readUntilRstStream(in), 0x2, "Expected RST_STREAM(INTERNAL_ERROR) for the failed stream");
      assertFalse(exceptionHandlerCalled.get());

      // A second stream on the same connection still gets a response.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1, 0x4 | 0x1, 3);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      assertEquals(readUntilResponseHeaders(in), 3);
      assertEquals(calls.get(), 2);
    }
  }
}
