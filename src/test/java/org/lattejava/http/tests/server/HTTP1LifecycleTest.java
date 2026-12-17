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

/**
 * Verifies that an HTTP/1.1 keep-alive connection's read-throughput measurement is scoped to the current request rather
 * than the connection's lifetime. A long idle keep-alive gap must not poison the throughput denominator and cause the
 * reaper to evict a healthy, slowly-dribbled follow-up request.
 * <p>
 * The follow-up request's <em>preamble</em> is dribbled (not its body): {@code HTTP1Connection} holds
 * {@code State.Read} for the entire header parse, so the slow-reader floor applies to the header dribble as one read
 * phase. The dribble rate (~2 KB/s) sits above the 1 KB/s floor, yet the
 * un-reset lifetime average — tiny bytes divided by the 10+ s that includes the idle gap — falls below it, so the old
 * reaper evicts mid-preamble. The phase epoch reset must let the new request survive.
 *
 * @author Brian Pontarelli
 */
public class HTTP1LifecycleTest extends BaseTest {
  @Test(groups = "timeouts")
  public void busyHandlerAfterSlowStartOfRequestBodyIsNotEvicted() throws Exception {
    // Use case: A handler that stops reading after a slow start to the body is not evicted while it works, because the
    // minimum read throughput only applies while a read is waiting on the client.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var received = new AtomicInteger(-1);
    byte[] slowStart = new byte[20];
    byte[] rest = new byte[8192];
    HTTPHandler handler = (req, res) -> {
      // Read the slow start of the body, work past the calculation delay without reading, then read the rest.
      var in = req.getInputStream();
      int total = in.readNBytes(slowStart.length).length;
      sleep(5_000);
      total += in.readAllBytes().length;
      received.set(total);
      res.setStatus(200);
    };

    try (var server = lifecycleServer(instrumenter).withHandler(handler)
                                                   .withMinimumReadThroughput(1024)
                                                   .withProcessingTimeoutDuration(Duration.ofSeconds(30))
                                                   .withReadThroughputCalculationDelayDuration(Duration.ofSeconds(2))
                                                   .start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(15_000);
      var out = socket.getOutputStream();

      // Trickle the start of the body within the calculation delay, leaving a measured rate far below the minimum.
      out.write(("POST / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nContent-Length: " + (slowStart.length + rest.length) + "\r\n\r\n").getBytes());
      out.flush();
      trickle(out, slowStart);

      // Send the rest at full speed while the handler is still busy.
      out.write(rest);
      out.flush();

      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertTrue(response.startsWith("HTTP/1.1 200 "), response);
      assertEquals(received.get(), slowStart.length + rest.length);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test
  public void closedConnectionsReleaseTheirBuffers() throws Exception {
    // Use case: A connection that has closed no longer holds its request and response buffers, so a run of short
    // connections doesn't add up in memory until the reaper's next pass.
    int bufferSize = 8 * 1024 * 1024;
    int connections = 8;
    try (var server = lifecycleServer(null).withRequestBufferSize(bufferSize)
                                           .withResponseBufferSize(bufferSize)
                                           .start()) {
      // Each round finishes well inside the reaper's interval, so a pass that happens to land in one round can't hide
      // the buffers in the others.
      for (int round = 0; round < 3; round++) {
        long before = retainedHeap();

        // Open connections one after another, each carrying one request the server answers and then closes.
        for (int i = 0; i < connections; i++) {
          try (var socket = new Socket("127.0.0.1", server.getActualPort())) {
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write("GET / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n".getBytes());
            String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            assertTrue(response.startsWith("HTTP/1.1 200 "), response);
          }
        }

        // Allow the last connection's thread a moment to end, then expect at most about one connection's buffers.
        long growth = Long.MAX_VALUE;
        for (int wait = 0; wait < 4 && growth >= 3L * bufferSize; wait++) {
          sleep(50);
          growth = retainedHeap() - before;
        }
        assertTrue(growth < 3L * bufferSize, "Round [" + round + "] retained [" + growth / (1024 * 1024) + "] MB after [" + connections + "] closed connections.");
      }
    }
  }

  @Test(groups = "timeouts")
  public void keepAliveFollowUpAfterRequestBodyIsNotEvicted() throws Exception {
    // Use case: After a request with a body, a connection that idles longer than the processing timeout still serves a
    // follow-up request with a slow handler, because the idle wait is charged to neither request.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var requests = new AtomicInteger();
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      // Only the follow-up request is slow.
      if (requests.incrementAndGet() > 1) {
        sleep(3_000);
      }
      res.setStatus(200);
    };

    try (var server = lifecycleServer(instrumenter).withHandler(handler)
                                                   .withProcessingTimeoutDuration(Duration.ofSeconds(5))
                                                   .withReadThroughputCalculationDelayDuration(Duration.ofMillis(100))
                                                   .start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(15_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();
      byte[] headers = "POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 400\r\n\r\n".getBytes();
      byte[] body = new byte[400];

      // The first request sends its body after the headers, so the handler reads it from the socket.
      out.write(headers);
      out.flush();
      Thread.sleep(200);
      out.write(body);
      out.flush();
      assertTrue(readFullResponse(in).startsWith("HTTP/1.1 200"));

      // Idle past the processing timeout and several reaper cycles with the finished body still attached.
      Thread.sleep(6_000);

      // The follow-up request arrives in one piece and its handler outlasts a reaper cycle.
      out.write(headers);
      out.write(body);
      out.flush();
      assertTrue(readFullResponse(in).startsWith("HTTP/1.1 200"));
      assertEquals(requests.get(), 2);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test(groups = "timeouts")
  public void keepAliveIdleGapDoesNotPoisonTheNextRequest() throws Exception {
    try (var server = new HTTPServer().withHandler((req, res) -> {
                                        req.getInputStream().readAllBytes();
                                        res.setStatus(200);
                                      })
                                      .withKeepAliveTimeoutDuration(Duration.ofSeconds(60))
                                      .withInitialReadTimeout(Duration.ofSeconds(30))
                                      .withMinimumReadThroughput(1024)
                                      .withReadThroughputCalculationDelayDuration(Duration.ofSeconds(1))
                                      .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0))
                                      .start()) {
      int port = server.getActualPort();
      try (var socket = new Socket("127.0.0.1", port)) {
        var out = socket.getOutputStream();
        var in = socket.getInputStream();

        out.write("GET / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\n\r\n".getBytes());
        out.flush();
        String first = readFullResponse(in);
        assertTrue(first.startsWith("HTTP/1.1 200"), "First request failed: [" + first + "]");

        // Idle keep-alive gap. Under the old reaper this poisons the lifetime read-throughput denominator: the read
        // epoch's firstReadInstant is still the first request's, so the second request measures against 10+ s.
        Thread.sleep(10_000);

        // Request 2 whose preamble is padded and dribbled at ~2 KB/s for ~6 s, above the 1 KB/s floor. The connection
        // sits in State.Read for the whole dribble, spanning multiple 2 s reaper cycles. The un-reset lifetime average
        // reads (tiny bytes / 10+ s) and the old reaper evicts mid-preamble; the fresh phase epoch must survive.
        var preamble = new StringBuilder("POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 0\r\nX-Pad: ");
        preamble.append("A".repeat(12_000));
        preamble.append("\r\n\r\n");
        byte[] bytes = preamble.toString().getBytes();
        for (int i = 0; i < bytes.length; i += 512) {
          out.write(bytes, i, Math.min(512, bytes.length - i));
          out.flush();
          Thread.sleep(250);
        }

        String response = readFullResponse(in);
        assertTrue(response.startsWith("HTTP/1.1 200"), "Second request after the idle gap was evicted: [" + response + "]");
      }
    }
  }

  @Test(groups = "timeouts")
  public void keepAliveTimeoutClosesIdleConnectionWithoutResponse() throws Exception {
    // Use case: A connection that idles past the keep-alive timeout after a request is closed with no response. The
    // close is expected, so nothing is reported and it isn't counted as an unexpected one.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var server = lifecycleServer(instrumenter).withKeepAliveTimeoutDuration(Duration.ofSeconds(1))
                                                   .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()))
                                                   .start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(10_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // A normal request keeps the connection alive.
      out.write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes());
      out.flush();
      assertTrue(readFullResponse(in).startsWith("HTTP/1.1 200"));

      // Idle until the server closes the connection.
      long start = System.currentTimeMillis();
      assertServerClosed(in);
      long elapsed = System.currentTimeMillis() - start;
      assertTrue(elapsed >= 900 && elapsed < 8_000, "The keep-alive close landed at [" + elapsed + "] ms");
      assertEquals(reported, List.of(), "Reported " + reported);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test(groups = "timeouts")
  public void maxConnectionAgeClosesIdleConnection() throws Exception {
    // Use case: A keep-alive connection older than the configured maximum age is closed by the reaper even while idle,
    // and the close is counted once.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    try (var server = lifecycleServer(instrumenter).withMaxConnectionAgeDuration(Duration.ofSeconds(1)).start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      long start = System.currentTimeMillis();
      socket.setSoTimeout(10_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // A normal request keeps the connection alive.
      out.write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes());
      out.flush();
      assertTrue(readFullResponse(in).startsWith("HTTP/1.1 200"));

      // Idle until the server closes the aged connection.
      assertServerClosed(in);
      long elapsed = System.currentTimeMillis() - start;
      assertTrue(elapsed >= 1_000 && elapsed < 8_000, "Max-age eviction landed at [" + elapsed + "] ms");
      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  @Test(groups = "timeouts")
  public void maxConnectionAgeNullClearsTheLimit() throws Exception {
    // Use case: Setting the maximum connection age back to null removes the limit, so an idle keep-alive connection
    // outlives the previously configured age and serves another request.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    HTTPServer configured = lifecycleServer(instrumenter).withMaxConnectionAgeDuration(Duration.ofSeconds(1))
                                                         .withMaxConnectionAgeDuration(null);
    assertNull(configured.configuration().getMaxConnectionAgeDuration());

    try (var server = configured.start(); var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(10_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      out.write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes());
      out.flush();
      assertTrue(readFullResponse(in).startsWith("HTTP/1.1 200"));

      // Idle past the cleared age and at least one reaper cycle, then reuse the connection.
      Thread.sleep(4_500);
      out.write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes());
      out.flush();
      assertTrue(readFullResponse(in).startsWith("HTTP/1.1 200"));
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test(groups = "timeouts")
  public void minimumReadThroughputDisabledAllowsSlowHeadersAndBody() throws Exception {
    // Use case: With the minimum read throughput disabled, a request whose headers and body are both trickled is
    // never evicted and the handler receives the whole body.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var received = new AtomicInteger(-1);
    try (var server = bodyServer(instrumenter, received).withMinimumReadThroughput(-1).start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(15_000);
      var out = socket.getOutputStream();

      // Trickle the headers and then the body, each across more than one reaper cycle.
      int bodyLength = 50;
      trickle(out, ("POST / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nContent-Length: " + bodyLength + "\r\n\r\n").getBytes());
      trickle(out, new byte[bodyLength]);

      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertTrue(response.startsWith("HTTP/1.1 200 "), response);
      assertEquals(received.get(), bodyLength);
    }
  }

  @Test(groups = "timeouts")
  public void pauseBeforeRequestBodyIsNotEvicted() throws Exception {
    // Use case: A client that waits before sending its body and then sends it above the minimum read throughput is not
    // evicted, because the wait before the first body byte is not measured.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var received = new AtomicInteger(-1);
    try (var server = bodyServer(instrumenter, received).start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(15_000);
      var out = socket.getOutputStream();

      // Send the headers, then nothing for longer than a reaper cycle.
      int pieces = 25;
      byte[] piece = new byte[4096];
      out.write(("POST / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nContent-Length: " + (pieces * piece.length) + "\r\n\r\n").getBytes());
      out.flush();
      Thread.sleep(3_000);

      // Send the body above the minimum, slowly enough that the pause would sink the rate if it counted.
      for (int i = 0; i < pieces; i++) {
        out.write(piece);
        out.flush();
        Thread.sleep(100);
      }

      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertTrue(response.startsWith("HTTP/1.1 200 "), response);
      assertEquals(received.get(), pieces * piece.length);
    }
  }

  @Test(groups = "timeouts")
  public void slowChunkedRequestBodyIsEvicted() throws Exception {
    // Use case: A chunked body trickled below the minimum read throughput is evicted while the handler is still
    // reading it, and the handler never answers.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var received = new AtomicInteger(-1);
    try (var server = bodyServer(instrumenter, received).start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(15_000);
      var out = socket.getOutputStream();

      // Send the headers at full speed, then trickle one chunk and the terminating chunk.
      out.write("POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n".getBytes());
      out.flush();
      byte[] data = new byte[400];
      var chunked = new ByteArrayOutputStream();
      chunked.write((Integer.toHexString(data.length) + "\r\n").getBytes());
      chunked.write(data);
      chunked.write("\r\n0\r\n\r\n".getBytes());
      long start = System.currentTimeMillis();
      Thread trickler = Thread.ofVirtual().start(() -> trickle(out, chunked.toByteArray()));

      assertServerClosed(socket.getInputStream());
      long elapsed = System.currentTimeMillis() - start;
      trickler.interrupt();

      assertTrue(elapsed < 8_000, "Slow-body eviction landed at [" + elapsed + "] ms");
      assertEquals(received.get(), -1);
      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  @Test(groups = "timeouts")
  public void slowHandlerReadingFastRequestBodyIsNotEvicted() throws Exception {
    // Use case: A handler that consumes a quickly sent body far below the minimum read throughput is not evicted,
    // because the time the handler spends between reads is not measured.
    var received = new AtomicInteger(-1);
    HTTPHandler handler = (req, res) -> {
      // Consume the body in small pieces with a pause between them.
      var in = req.getInputStream();
      byte[] piece = new byte[100];
      int total = 0;
      int read;
      while ((read = in.readNBytes(piece, 0, piece.length)) > 0) {
        total += read;
        sleep(250);
      }
      received.set(total);
      res.setStatus(200);
    };

    try (var server = new HTTPServer().withHandler(handler)
                                      .withProcessingTimeoutDuration(Duration.ofSeconds(30))
                                      .withReadThroughputCalculationDelayDuration(Duration.ofMillis(100))
                                      .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0))
                                      .start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(15_000);
      var out = socket.getOutputStream();

      // Send the headers on their own so the handler reads the body from the socket, then the whole body at once.
      byte[] body = new byte[1200];
      out.write(("POST / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nContent-Length: " + body.length + "\r\n\r\n").getBytes());
      out.flush();
      Thread.sleep(200);
      out.write(body);
      out.flush();

      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertTrue(response.startsWith("HTTP/1.1 200 "), response);
      assertEquals(received.get(), body.length);
    }
  }

  @Test(groups = "timeouts")
  public void slowPreambleIsEvicted() throws Exception {
    // Use case: A follow-up request whose preamble is trickled below the minimum read throughput is evicted by the
    // reaper before the handler runs, and the eviction is counted once.
    var calls = new AtomicInteger();
    var instrumenter = new ThreadSafeCountingInstrumenter();
    try (var server = new HTTPServer().withHandler((req, res) -> {
                                        calls.incrementAndGet();
                                        res.setStatus(200);
                                      })
                                      .withInstrumenter(instrumenter)
                                      .withKeepAliveTimeoutDuration(Duration.ofSeconds(60))
                                      .withInitialReadTimeout(Duration.ofSeconds(30))
                                      .withMinimumReadThroughput(512)
                                      .withReadThroughputCalculationDelayDuration(Duration.ofMillis(100))
                                      .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0))
                                      .start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(10_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // A first request at full speed so the follow-up is measured on its own read epoch.
      out.write("GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes());
      out.flush();
      assertTrue(readFullResponse(in).startsWith("HTTP/1.1 200"));

      // Trickle the second preamble a few bytes at a time, far below the floor, until the server closes the socket.
      long start = System.currentTimeMillis();
      Thread trickler = Thread.ofVirtual().start(() -> {
        byte[] preamble = ("GET / HTTP/1.1\r\nHost: localhost\r\nX-Pad: " + "A".repeat(1_000) + "\r\n\r\n").getBytes();
        try {
          for (int i = 0; i < preamble.length; i += 4) {
            out.write(preamble, i, Math.min(4, preamble.length - i));
            out.flush();
            Thread.sleep(100);
          }
        } catch (IOException | InterruptedException ignore) {
          // The server closed the connection.
        }
      });

      assertServerClosed(in);
      long elapsed = System.currentTimeMillis() - start;
      trickler.interrupt();
      assertTrue(elapsed < 8_000, "Slow-read eviction landed at [" + elapsed + "] ms");
      assertEquals(calls.get(), 1);
      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  @Test(groups = "timeouts")
  public void slowRequestBodyAfterExpectContinueIsEvicted() throws Exception {
    // Use case: A client that is told to continue and then trickles its body below the minimum read throughput is
    // evicted while the handler is still reading it, and the handler never answers.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var received = new AtomicInteger(-1);
    try (var server = bodyServer(instrumenter, received).start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(15_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // Send the headers and wait for the interim response.
      out.write("POST / HTTP/1.1\r\nHost: localhost\r\nExpect: 100-continue\r\nContent-Length: 400\r\n\r\n".getBytes());
      out.flush();
      assertTrue(readFullResponse(in).startsWith("HTTP/1.1 100 "));

      // Trickle the body.
      long start = System.currentTimeMillis();
      Thread trickler = Thread.ofVirtual().start(() -> trickle(out, new byte[400]));

      assertServerClosed(in);
      long elapsed = System.currentTimeMillis() - start;
      trickler.interrupt();

      assertTrue(elapsed < 8_000, "Slow-body eviction landed at [" + elapsed + "] ms");
      assertEquals(received.get(), -1);
      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  @Test(groups = "timeouts")
  public void slowRequestBodyIsEvicted() throws Exception {
    // Use case: Under the default minimum read throughput, a body trickled below it is evicted while the handler is
    // still reading it, and the handler never answers.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var received = new AtomicInteger(-1);
    try (var server = bodyServer(instrumenter, received).start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(15_000);
      var out = socket.getOutputStream();

      // Send the headers at full speed, then trickle the body.
      out.write("POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 400\r\n\r\n".getBytes());
      out.flush();
      long start = System.currentTimeMillis();
      Thread trickler = Thread.ofVirtual().start(() -> trickle(out, new byte[400]));

      assertServerClosed(socket.getInputStream());
      long elapsed = System.currentTimeMillis() - start;
      trickler.interrupt();

      assertTrue(elapsed < 8_000, "Slow-body eviction landed at [" + elapsed + "] ms");
      assertEquals(received.get(), -1);
      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  @Test(groups = "timeouts")
  public void slowRequestBodyIsEvictedWithoutReportingTheFailedRead() throws Exception {
    // Use case: When a body trickled below the minimum read throughput is evicted while the handler reads the whole
    // body through the request, the read the eviction fails reaches the server wrapped. It isn't reported as an
    // unexpected exception, and the closed connection is counted once, by the eviction.
    var handlerThread = new CompletableFuture<Thread>();
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, res) -> {
      handlerThread.complete(Thread.currentThread());
      try {
        req.getBodyBytes();
      } catch (BodyException e) {
        thrown.set(e);
        throw e;
      }
      res.setStatus(200);
    };

    var instrumenter = new ThreadSafeCountingInstrumenter();
    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var server = lifecycleServer(instrumenter)
        .withHandler(handler)
        .withReadThroughputCalculationDelayDuration(Duration.ofMillis(100))
        .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()))
        .start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(15_000);
      var out = socket.getOutputStream();

      // Send the headers at full speed, then trickle the body until the server closes the connection.
      out.write("POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 400\r\n\r\n".getBytes());
      out.flush();
      Thread trickler = Thread.ofVirtual().start(() -> trickle(out, new byte[400]));

      assertServerClosed(socket.getInputStream());
      trickler.interrupt();

      // The handler failed on the read the eviction ended, and the server finished with the connection.
      assertTrue(handlerThread.get(5, TimeUnit.SECONDS).join(Duration.ofSeconds(5)), "The handler never completed");
      assertTrue(thrown.get() instanceof BodyException, String.valueOf(thrown.get()));
      assertTrue(thrown.get().getCause() instanceof SocketException, String.valueOf(thrown.get().getCause()));
      assertEquals(reported, List.of(), "Reported " + reported);
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  @Test(groups = "timeouts")
  public void slowUnreadRequestBodyIsEvictedWhileDraining() throws Exception {
    // Use case: When the handler answers without reading the body, a body trickled below the minimum read throughput
    // is evicted while the server drains it, after the response was sent.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    try (var server = lifecycleServer(instrumenter).withReadThroughputCalculationDelayDuration(Duration.ofMillis(100)).start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(15_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // Send the headers at full speed, then trickle the body.
      out.write("POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: 400\r\n\r\n".getBytes());
      out.flush();
      long start = System.currentTimeMillis();
      Thread trickler = Thread.ofVirtual().start(() -> trickle(out, new byte[400]));

      // The handler's response arrives, then the server closes the connection instead of waiting for the body.
      assertTrue(readFullResponse(in).startsWith("HTTP/1.1 200"));
      assertServerClosed(in);
      long elapsed = System.currentTimeMillis() - start;
      trickler.interrupt();

      assertTrue(elapsed < 8_000, "Slow-body eviction landed at [" + elapsed + "] ms");
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  @Test(groups = "timeouts")
  public void stalledRequestBodyIsClosedByTheProcessingTimeout() throws Exception {
    // Use case: A client that sends part of its body quickly and then goes silent is not evicted for slow reading,
    // since only completed reads are measured. The processing timeout closes it and the handler never answers.
    var instrumenter = new ThreadSafeCountingInstrumenter();
    var received = new AtomicInteger(-1);
    Duration processingTimeout = Duration.ofSeconds(3);
    try (var server = bodyServer(instrumenter, received).withProcessingTimeoutDuration(processingTimeout).start();
         var socket = new Socket("127.0.0.1", server.getActualPort())) {
      socket.setSoTimeout(15_000);
      var out = socket.getOutputStream();

      // Send the headers, then the start of the body in two quick pieces so a healthy rate is measured.
      byte[] piece = new byte[4096];
      out.write(("POST / HTTP/1.1\r\nHost: localhost\r\nContent-Length: " + (piece.length * 4) + "\r\n\r\n").getBytes());
      out.flush();
      for (int i = 0; i < 2; i++) {
        Thread.sleep(50);
        out.write(piece);
        out.flush();
      }

      // Send nothing more. The close comes from the processing timeout, so it can't land before that has passed.
      long start = System.currentTimeMillis();
      assertServerClosed(socket.getInputStream());
      long elapsed = System.currentTimeMillis() - start;

      assertTrue(elapsed >= processingTimeout.toMillis() - 500 && elapsed < 10_000, "Stalled-body close landed at [" + elapsed + "] ms");
      assertEquals(received.get(), -1);
      assertEquals(instrumenter.getAcceptedRequests(), 1);
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  private void assertServerClosed(InputStream in) throws IOException {
    // The server's close shows up as EOF, or as a reset when it closed with our unread bytes still queued.
    try {
      byte[] leftover = in.readAllBytes();
      assertEquals(leftover.length, 0, "Unexpected bytes before close: " + new String(leftover));
    } catch (SocketException e) {
      assertTrue(e.getMessage().contains("reset"), "Unexpected socket failure: " + e);
    }
  }

  private HTTPServer bodyServer(Instrumenter instrumenter, AtomicInteger received) {
    // The handler reads the whole body and records its length. The read throughput is measured almost at once.
    return lifecycleServer(instrumenter).withHandler((req, res) -> {
                                          received.set(req.getInputStream().readAllBytes().length);
                                          res.setStatus(200);
                                        })
                                        .withReadThroughputCalculationDelayDuration(Duration.ofMillis(100));
  }

  private HTTPServer lifecycleServer(Instrumenter instrumenter) {
    return new HTTPServer().withHandler((req, res) -> res.setStatus(200))
                           .withInstrumenter(instrumenter)
                           .withKeepAliveTimeoutDuration(Duration.ofSeconds(60))
                           .withInitialReadTimeout(Duration.ofSeconds(30))
                           .withListener(new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0));
  }

  private String readFullResponse(InputStream in) throws IOException {
    var buf = new StringBuilder();
    byte[] chunk = new byte[4096];
    // Responses here are small and Connection: keep-alive; read the headers by draining until the header terminator.
    // Both responses carry Content-Length: 0, so the header block is the entire response.
    while (!buf.toString().contains("\r\n\r\n")) {
      int n = in.read(chunk);
      if (n < 0) {
        break;
      }
      buf.append(new String(chunk, 0, n));
    }
    return buf.toString();
  }

  private void trickle(OutputStream out, byte[] bytes) {
    // Two bytes at a time with a pause between them, far below any minimum read throughput.
    try {
      for (int i = 0; i < bytes.length; i += 2) {
        out.write(bytes, i, Math.min(2, bytes.length - i));
        out.flush();
        Thread.sleep(100);
      }
    } catch (IOException | InterruptedException ignore) {
      // The server closed the connection, or the test is done with the trickle.
    }
  }
}
