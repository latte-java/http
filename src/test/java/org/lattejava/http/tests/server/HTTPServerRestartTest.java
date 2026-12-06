/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module java.net.http;
import module org.lattejava.http;
import module org.testng;

import static org.testng.Assert.*;

/**
 * Verifies that an {@link HTTPServer} whose start fails, or that has been closed, can be started again and serves
 * requests.
 *
 * @author Daniel DeGroff
 */
public class HTTPServerRestartTest extends BaseTest {
  @Test
  public void closeAfterFailedStartIsSafe() throws Exception {
    // Use case: Closing a server whose start failed does not throw, leaves it unstarted, and can be repeated.
    try (var blocker = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      var server = makeServer("http", okHandler(), new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), blocker.getLocalPort()));
      expectThrows(IllegalStateException.class, server::start);

      server.close();
      assertNull(server.getContext());
      assertEquals(server.getActualPort(), -1);

      server.close();
      assertNull(server.getContext());
    }
  }

  @Test
  public void closeThenStartServesRequests() throws Exception {
    // Use case: A server that was started and then closed binds again on the next start and serves requests.
    int port = freePort();
    var server = makeServer("http", okHandler(), new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), port));
    try (server) {
      // First run
      server.start();
      assertOK(port);

      // Close releases the port and clears the context
      server.close();
      assertNull(server.getContext());
      assertEquals(server.getActualPort(), -1);
      assertPortFree(port);

      // Second run on the same instance
      server.start();
      assertNotNull(server.getContext());
      assertEquals(server.getActualPort(), port);
      assertOK(port);
    }
  }

  @Test
  public void failedStartReleasesListenersThatDidBind() throws Exception {
    // Use case: When a later listener fails to bind, the listeners that bound before it are shut down and their ports
    // released, and the server starts once the busy port is free.
    int goodPort = freePort();
    var blocker = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    int busyPort = blocker.getLocalPort();
    var server = makeServer("http", okHandler(), new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), goodPort))
        .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), busyPort));
    try (server) {
      // The second listener collides with the blocker
      expectThrows(IllegalStateException.class, server::start);
      assertNull(server.getContext());
      assertEquals(server.getActualPort(), -1);
      assertPortFree(goodPort);

      // Free the busy port and start again
      blocker.close();
      server.start();
      assertOK(goodPort);
      assertOK(busyPort);
    } finally {
      blocker.close();
    }
  }

  @Test
  public void startAfterFailedStartServesRequests() throws Exception {
    // Use case: A start that fails because the port is in use leaves the server unstarted, and a later start binds
    // the port once it is free and serves requests.
    var blocker = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    int port = blocker.getLocalPort();
    var server = makeServer("http", okHandler(), new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), port));
    try (server) {
      // First start fails on the bind
      var e = expectThrows(IllegalStateException.class, server::start);
      assertTrue(e.getCause() instanceof BindException, "Expected a BindException cause but got [" + e.getCause() + "]");
      assertNull(server.getContext());
      assertEquals(server.getActualPort(), -1);

      // Retry once the port is free
      blocker.close();
      server.start();
      assertNotNull(server.getContext());
      assertEquals(server.getActualPort(), port);
      assertOK(port);
    } finally {
      blocker.close();
    }
  }

  @Test
  public void startTwiceIsNoOp() throws Exception {
    // Use case: Starting a server that is already running keeps the existing listener and context.
    var server = makeServer("http", okHandler(), new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0));
    try (server) {
      server.start();
      HTTPContext context = server.getContext();
      int port = server.getActualPort();

      server.start();
      assertSame(server.getContext(), context);
      assertEquals(server.getActualPort(), port);
      assertOK(port);
    }
  }

  private static void assertPortFree(int port) throws IOException {
    try (var ignore = new ServerSocket(port, 50, InetAddress.getLoopbackAddress())) {
      // Bound, so the server released it
    }
  }

  private static int freePort() throws IOException {
    try (var socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
      return socket.getLocalPort();
    }
  }

  private static HTTPHandler okHandler() {
    return (_, res) -> {
      res.setStatus(200);
      res.getOutputStream().write("ok".getBytes(StandardCharsets.UTF_8));
      res.getOutputStream().close();
    };
  }

  private void assertOK(int port) throws Exception {
    try (var client = HttpClient.newHttpClient()) {
      var response = client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/")).GET().build(),
          HttpResponse.BodyHandlers.ofString());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), "ok");
    }
  }
}
