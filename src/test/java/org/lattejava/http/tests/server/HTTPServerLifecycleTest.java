/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;

import org.testng.annotations.Test;

import static org.testng.Assert.*;

/**
 * Covers {@link HTTPServer} start: idempotent start, cleanup when a listener fails to bind, and the smallest pending
 * connection backlog.
 */
public class HTTPServerLifecycleTest extends BaseTest {
  @Test
  public void listenerBindFailureCleansUpStartedListeners() throws Exception {
    // Use case: When a later listener cannot bind, start() throws an IllegalStateException caused by the bind failure
    // and closes the listeners that had already started, releasing their ports.
    int freePort;
    try (var probe = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      freePort = probe.getLocalPort();
    }

    var instrumenter = new ThreadSafeCountingInstrumenter();
    try (var blocker = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      var server = new HTTPServer().withHandler((_, res) -> res.setStatus(200))
                                   .withInstrumenter(instrumenter)
                                   .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), freePort))
                                   .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), blocker.getLocalPort()));

      var e = expectThrows(IllegalStateException.class, server::start);
      assertTrue(e.getCause() instanceof BindException, "Expected a BindException cause, got: " + e.getCause());

      // Only the first listener started, and its port is free again.
      assertEquals(instrumenter.getServers(), 1);
      try (var rebound = new ServerSocket(freePort, 50, InetAddress.getLoopbackAddress())) {
        assertEquals(rebound.getLocalPort(), freePort);
      }
    }
  }

  @Test
  public void maxPendingSocketConnectionsServesRequests() throws Exception {
    // Use case: A server configured with the smallest accepted pending-connection backlog starts and serves requests.
    var server = new HTTPServer().withHandler((_, res) -> res.setStatus(200))
                                 .withMaxPendingSocketConnections(25)
                                 .withSendDateHeader(false)
                                 .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0));
    assertEquals(server.configuration().getMaxPendingSocketConnections(), 25);

    try (var ignore = server.start(); var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(10_000);
      assertEquals(sendAndReadUntilClose(socket, "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"), "HTTP/1.1 200 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
    }
  }

  @Test
  public void startIsIdempotent() throws Exception {
    // Use case: Calling start() on a running server is a no-op that returns the same server and context without
    // binding its listeners a second time.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var server = new HTTPServer().withHandler((_, res) -> res.setStatus(200))
                                 .withInstrumenter(instrumenter)
                                 .withSendDateHeader(false)
                                 .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0));
    assertNull(server.getContext());
    assertEquals(server.getActualPort(), -1);

    try (var started = server.start()) {
      HTTPContext context = server.getContext();
      int port = server.getActualPort();
      assertNotNull(context);

      // The second start returns the same instance and changes nothing.
      assertSame(server.start(), started);
      assertSame(server.getContext(), context);
      assertEquals(server.getActualPort(), port);
      assertEquals(instrumenter.getServers(), 1);

      // The original listener still serves requests.
      try (var socket = new Socket("127.0.0.1", port)) {
        socket.setSoTimeout(10_000);
        assertEquals(sendAndReadUntilClose(socket, "GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"), "HTTP/1.1 200 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      }
    }
  }
}
