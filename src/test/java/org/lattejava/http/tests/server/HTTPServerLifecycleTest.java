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
 * Covers {@link HTTPServer} start and close: idempotent start, cleanup when a listener fails to bind, and how close()
 * treats a handler that is still running.
 */
public class HTTPServerLifecycleTest {
  @Test
  public void closeDoesNotWaitForInFlightHandler() throws Exception {
    // Use case: Closing the server while a handler is blocked returns within the shutdown duration without waiting for
    // the handler, and the handler's thread is interrupted.
    var handlerStarted = new CountDownLatch(1);
    var handlerInterrupted = new CountDownLatch(1);
    HTTPHandler handler = (_, res) -> {
      handlerStarted.countDown();
      try {
        Thread.sleep(30_000);
      } catch (InterruptedException e) {
        handlerInterrupted.countDown();
      }
      res.setStatus(200);
    };

    var server = new HTTPServer().withHandler(handler)
                                 .withShutdownDuration(Duration.ofSeconds(3))
                                 .withProcessingTimeoutDuration(Duration.ofSeconds(60))
                                 .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0))
                                 .start();
    try (var socket = new Socket("127.0.0.1", server.getActualPort())) {
      // Get a request into the handler.
      socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.UTF_8));
      assertTrue(handlerStarted.await(5, TimeUnit.SECONDS), "The handler never started");

      // Close while the handler is still sleeping.
      long start = System.currentTimeMillis();
      server.close();
      long elapsed = System.currentTimeMillis() - start;

      assertTrue(elapsed < 3_000, "close() took [" + elapsed + "] ms");
      assertTrue(handlerInterrupted.await(5, TimeUnit.SECONDS), "The in-flight handler was not interrupted");
    }
  }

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
                                 .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0));
    assertEquals(server.configuration().getMaxPendingSocketConnections(), 25);

    try (var ignore = server.start(); var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertTrue(response.startsWith("HTTP/1.1 200 "), response);
    }
  }

  @Test
  public void startIsIdempotent() throws Exception {
    // Use case: Calling start() on a running server is a no-op that returns the same server and context without
    // binding its listeners a second time.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var server = new HTTPServer().withHandler((_, res) -> res.setStatus(200))
                                 .withInstrumenter(instrumenter)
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
        socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.UTF_8));
        String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(response.startsWith("HTTP/1.1 200 "), response);
      }
    }
  }
}
