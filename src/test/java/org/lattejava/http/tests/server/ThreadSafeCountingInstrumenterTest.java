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
 * Drives real HTTP/1.1 traffic through a server and checks every {@link ThreadSafeCountingInstrumenter} counter.
 */
public class ThreadSafeCountingInstrumenterTest extends BaseTest {
  @Test
  public void countersTrackRealTraffic() throws Exception {
    // Use case: A chunked request answered with a chunked response, followed by a malformed request, moves each
    // counter by exactly what happened: connections, requests, bytes in and out, chunking, workers and closes.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var workersDuringHandler = new AtomicLong(-1);
    byte[] responseBody = "response-body".getBytes(StandardCharsets.UTF_8);
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      workersDuringHandler.set(instrumenter.getWorkers());
      res.setStatus(200);
      var out = res.getOutputStream();
      out.write(responseBody);
      out.close();
    };

    try (var server = new HTTPServer().withHandler(handler)
                                      .withInstrumenter(instrumenter)
                                      .withSendDateHeader(false)
                                      .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0))
                                      .start()) {
      assertEquals(instrumenter.getServers(), 1);

      // A chunked request whose response has no declared length, so it is chunked too.
      byte[] request = """
          POST / HTTP/1.1\r
          Host: localhost\r
          Connection: close\r
          Transfer-Encoding: chunked\r
          \r
          5\r
          hello\r
          0\r
          \r
          """.getBytes(StandardCharsets.UTF_8);
      try (var socket = new Socket("127.0.0.1", server.getActualPort())) {
        socket.setSoTimeout(10_000);
        socket.getOutputStream().write(request);
        String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(response, """
            HTTP/1.1 200 \r
            connection: close\r
            transfer-encoding: chunked\r
            \r
            d\r
            response-body\r
            0\r
            \r
            """);
      }

      waitFor(() -> instrumenter.getWorkers() == 0);
      assertEquals(workersDuringHandler.get(), 1);
      assertEquals(instrumenter.getAcceptedConnections(), 1);
      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getBytesRead(), request.length);
      assertEquals(instrumenter.getBytesWritten(), responseBody.length);
      assertEquals(instrumenter.getChunkedRequests(), 1);
      assertEquals(instrumenter.getChunkedResponses(), 1);
      assertEquals(instrumenter.getBadRequests(), 0);
      assertEquals(instrumenter.getClosedConnections(), 0);

      // A request without a Host header is rejected with a 400 and an unexpected close.
      try (var socket = new Socket("127.0.0.1", server.getActualPort())) {
        socket.setSoTimeout(10_000);
        assertEquals(sendAndReadUntilClose(socket, "GET / HTTP/1.1\r\n\r\n"),
            "HTTP/1.1 400 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      }

      waitFor(() -> instrumenter.getWorkers() == 0);
      assertEquals(instrumenter.getAcceptedConnections(), 2);
      assertEquals(instrumenter.getAcceptedRequests(), 2);
      assertEquals(instrumenter.getBadRequests(), 1);
      assertEquals(instrumenter.getClosedConnections(), 1);
      assertEquals(instrumenter.getBytesWritten(), responseBody.length);
      assertEquals(instrumenter.getServers(), 1);
    }
  }

  private void waitFor(BooleanSupplier condition) throws InterruptedException {
    long deadline = System.currentTimeMillis() + 5_000;
    while (!condition.getAsBoolean()) {
      assertTrue(System.currentTimeMillis() < deadline, "Condition not met within the deadline");
      Thread.sleep(10);
    }
  }
}
