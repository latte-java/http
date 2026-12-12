/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import java.time.Duration;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

import static org.testng.Assert.*;

/**
 * A request handler that fails with an IO exception on HTTP/1.1. A failed read or write on a connection the client has
 * left is expected, whether the handler lets it propagate or has to wrap it. An IO failure of the handler's own, while
 * the client is still connected, is reported and answered.
 */
public class HTTP1HandlerExceptionTest extends BaseTest {
  private static final String CompressedGetRequest = """
      GET / HTTP/1.1\r
      Host: localhost\r
      Accept-Encoding: gzip\r
      \r
      """;

  private static final String GetRequest = """
      GET / HTTP/1.1\r
      Host: localhost\r
      \r
      """;

  // A chunked request that sends one chunk and no last chunk, so a handler that reads the body waits on the client.
  private static final String UnfinishedChunkedPostRequest = """
      POST / HTTP/1.1\r
      Host: localhost\r
      Transfer-Encoding: chunked\r
      \r
      32\r
      """ + "x".repeat(50) + "\r\n";

  // A request that declares more body than it sends, so a handler that reads the body waits on the client.
  private static final String UnfinishedPostRequest = """
      POST / HTTP/1.1\r
      Host: localhost\r
      Content-Length: 100\r
      \r
      """ + "x".repeat(50);

  @Test
  public void cyclicCauseChain_afterClientLeft_callsExceptionHandler() throws Exception {
    // Use case: A handler that fails with exceptions that are each other's cause, after its write to a client that has
    // left failed, is still reported. The search for an IO failure among the causes ends.
    var clientLeft = new CountDownLatch(1);
    var handlerThread = new CompletableFuture<Thread>();
    var thrown = new IllegalStateException("Bad state");
    thrown.initCause(new IllegalArgumentException("Bad argument", thrown));
    HTTPHandler handler = (_, res) -> {
      handlerThread.complete(Thread.currentThread());
      try {
        writeUntilFailure("write", res, clientLeft);
      } catch (IOException e) {
        throw thrown;
      }
    };

    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var ignore = makeServer("http", handler)
        .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()))
        .start()) {
      // Send the request, and reset the connection once the handler is running.
      leaveWhileHandling("http", GetRequest, handlerThread, clientLeft);

      assertEquals(reported.size(), 1);
      assertSame(reported.getFirst(), thrown);
    }
  }

  @DataProvider
  public Object[][] failuresAfterClientLeft() {
    // The scheme, what the handler is doing on the connection when the client leaves, and how the failure leaves the
    // handler: as it was thrown, wrapped in an unchecked exception, or wrapped in an IO exception of the handler's own.
    return new Object[][]{
        {"http", "write", "bare"},
        {"http", "write", "unchecked"},
        {"http", "write", "checked"},
        {"http", "writeCompressed", "unchecked"},
        {"http", "writeUnbuffered", "unchecked"},
        {"http", "writeWithWriter", "unchecked"},
        {"https", "write", "unchecked"},
        {"http", "read", "bare"},
        {"http", "read", "unchecked"},
        {"http", "read", "checked"},
        {"http", "readChunked", "unchecked"},
        {"http", "closeBody", "unchecked"}
    };
  }

  @Test(dataProvider = "failuresAfterClientLeft")
  public void ioFailure_afterClientLeft_isNotReported(String scheme, String action, String passedOn) throws Exception {
    // Use case: A handler whose read or write fails because the client reset the connection has nobody to answer. The
    // failure is expected however it leaves the handler: the unexpected exception handler isn't called and the close
    // isn't counted as an unexpected one.
    var clientLeft = new CountDownLatch(1);
    var handlerThread = new CompletableFuture<Thread>();
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, res) -> {
      handlerThread.complete(Thread.currentThread());
      try {
        switch (action) {
          case "closeBody" -> req.getInputStream().close();
          case "read", "readChunked" -> req.getInputStream().readAllBytes();
          default -> writeUntilFailure(action, res, clientLeft);
        }
      } catch (IOException e) {
        Exception failure = switch (passedOn) {
          case "checked" -> new IOException("Unable to handle the request.", e);
          case "unchecked" -> new UncheckedIOException(e);
          default -> e;
        };
        thrown.set(failure);
        throw failure;
      }
    };

    var instrumenter = new ThreadSafeCountingInstrumenter();
    var reported = new CopyOnWriteArrayList<Throwable>();
    var server = makeServer(scheme, handler, instrumenter)
        .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()));
    if (action.equals("writeUnbuffered")) {
      server.withResponseBufferSize(-1);
    }

    try (var ignore = server.start()) {
      // Send the request, and reset the connection once the handler is running.
      String request = switch (action) {
        case "closeBody", "read" -> UnfinishedPostRequest;
        case "readChunked" -> UnfinishedChunkedPostRequest;
        case "writeCompressed" -> CompressedGetRequest;
        default -> GetRequest;
      };
      leaveWhileHandling(scheme, request, handlerThread, clientLeft);

      // The handler failed on this connection's socket and passed the failure on in the expected shape. TLS decides the
      // type of the failure, so only the plain connection's is asserted.
      Throwable failure = thrown.get();
      assertNotNull(failure, "The handler's read or write never failed");
      if (scheme.equals("http")) {
        Throwable socketFailure = passedOn.equals("bare") ? failure : failure.getCause();
        assertTrue(socketFailure instanceof SocketException, String.valueOf(failure));
      }

      if (!passedOn.equals("bare")) {
        assertSame(failure.getClass(), passedOn.equals("checked") ? IOException.class : UncheckedIOException.class);
      }

      // Nothing is reported, and the close is an expected one.
      assertEquals(reported, List.of(), "Reported " + reported);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @Test
  public void ownFailure_afterClientLeft_callsExceptionHandler() throws Exception {
    // Use case: A handler that notices the client has left and then fails for a reason of its own is still reported to
    // the unexpected exception handler, so that a client that left doesn't hide the handler's failure.
    var clientLeft = new CountDownLatch(1);
    var handlerThread = new CompletableFuture<Thread>();
    var thrown = new IllegalStateException("Bad state");
    HTTPHandler handler = (_, res) -> {
      handlerThread.complete(Thread.currentThread());
      try {
        writeUntilFailure("write", res, clientLeft);
      } catch (IOException e) {
        throw thrown;
      }
    };

    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var ignore = makeServer("http", handler)
        .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()))
        .start()) {
      // Send the request, and reset the connection once the handler is running.
      leaveWhileHandling("http", GetRequest, handlerThread, clientLeft);

      assertEquals(reported.size(), 1);
      assertSame(reported.getFirst(), thrown);
    }
  }

  @Test
  public void ownWrappedIOFailure_afterFailedWrite_isNotReported() throws Exception {
    // Use case: A handler that swallows the failed write to a client that has left, and then fails on IO of its own
    // and wraps that, is not reported. The server can't tell that failure from the failed write passed on, and there
    // is nobody to answer either way.
    var clientLeft = new CountDownLatch(1);
    var handlerThread = new CompletableFuture<Thread>();
    HTTPHandler handler = (_, res) -> {
      handlerThread.complete(Thread.currentThread());
      try {
        writeUntilFailure("write", res, clientLeft);
      } catch (IOException ignore) {
      }

      throw new UncheckedIOException(new IOException("Bad read"));
    };

    var instrumenter = new ThreadSafeCountingInstrumenter();
    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var ignore = makeServer("http", handler, instrumenter)
        .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()))
        .start()) {
      // Send the request, and reset the connection once the handler is running.
      leaveWhileHandling("http", GetRequest, handlerThread, clientLeft);

      assertEquals(reported, List.of(), "Reported " + reported);
      assertEquals(instrumenter.getClosedConnections(), 0);
    }
  }

  @DataProvider
  public Object[][] ownIOFailuresAfterTruncatedBody() {
    // The IO failure the handler wraps after it swallowed the truncated body, and whether the client is answered. The
    // first two are of the kinds a body that stops arriving causes.
    return new Object[][]{
        {new ConnectException("Connection refused"), false},
        {new EOFException("Bad file"), false},
        {new IOException("Bad read"), true}
    };
  }

  @Test(dataProvider = "ownIOFailuresAfterTruncatedBody")
  public void ownWrappedIOFailure_afterTruncatedBody(IOException cause, boolean answered) throws Exception {
    // Use case: A handler that swallows the failed read of a body the client stopped sending, and then wraps an IO
    // failure of its own, is reported and answered unless that failure is of a kind a body that stops arriving also
    // causes. The server can't tell those apart, so it closes the connection with no response and reports nothing.
    var thrown = new UncheckedIOException(cause);
    HTTPHandler handler = (req, _) -> {
      try {
        req.getBodyBytes();
      } catch (BodyException ignore) {
      }

      throw thrown;
    };

    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var ignore = makeServer("http", handler)
        .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()))
        .start(); var socket = makeClientSocket("http")) {
      // Send part of the declared body, then close the write side and wait for the response.
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write(UnfinishedPostRequest.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      socket.shutdownOutput();

      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertEquals(response, answered ? """
          HTTP/1.1 500 \r
          connection: close\r
          content-length: 0\r
          \r
          """ : "");
      assertEquals(reported, answered ? List.of(thrown) : List.of(), "Reported " + reported);
    }
  }

  @Test
  public void wrappedIOException_afterClientLeft_isNotLoggedAsError() throws Exception {
    // Use case: With the default unexpected exception handler, a handler that wraps the failed write to a client that
    // has left produces no error in the server's log.
    var clientLeft = new CountDownLatch(1);
    var handlerThread = new CompletableFuture<Thread>();
    HTTPHandler handler = (_, res) -> {
      handlerThread.complete(Thread.currentThread());
      try {
        writeUntilFailure("write", res, clientLeft);
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
    };

    // Collect the errors the server logs.
    var errors = new CopyOnWriteArrayList<String>();
    var capture = new Handler() {
      @Override
      public void close() {
      }

      @Override
      public void flush() {
      }

      @Override
      public void publish(LogRecord record) {
        if (record.getLevel().intValue() >= java.util.logging.Level.SEVERE.intValue()) {
          errors.add(record.getMessage() + " " + record.getThrown());
        }
      }
    };

    var serverLogger = java.util.logging.Logger.getLogger("org.lattejava.http");
    serverLogger.addHandler(capture);
    try (var ignore = makeServer("http", handler).start()) {
      // Send the request, and reset the connection once the handler is running.
      leaveWhileHandling("http", GetRequest, handlerThread, clientLeft);

      assertEquals(errors, List.of(), "Logged " + errors);
    } finally {
      serverLogger.removeHandler(capture);
    }
  }

  @DataProvider
  public Object[][] wrapperDepths() {
    // The number of exceptions wrapped around the failed write, and whether the failure is reported: the deepest
    // wrapping the server still looks through, and one past it.
    return new Object[][]{
        {15, false},
        {16, true}
    };
  }

  @Test(dataProvider = "wrapperDepths")
  public void wrappedIOException_afterClientLeft_wrapperDepth(int wrappers, boolean expectReported) throws Exception {
    // Use case: The failed write to a client that has left is recognized through several wrapping exceptions. The
    // search has a limit, and a failure wrapped deeper than the limit is reported as the handler's own.
    var clientLeft = new CountDownLatch(1);
    var handlerThread = new CompletableFuture<Thread>();
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (_, res) -> {
      handlerThread.complete(Thread.currentThread());
      try {
        writeUntilFailure("write", res, clientLeft);
      } catch (IOException e) {
        RuntimeException failure = new UncheckedIOException(e);
        for (int i = 1; i < wrappers; i++) {
          failure = new IllegalStateException("Bad state", failure);
        }

        thrown.set(failure);
        throw failure;
      }
    };

    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var ignore = makeServer("http", handler)
        .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()))
        .start()) {
      // Send the request, and reset the connection once the handler is running.
      leaveWhileHandling("http", GetRequest, handlerThread, clientLeft);

      assertNotNull(thrown.get(), "The handler's write never failed");
      assertEquals(reported, expectReported ? List.of(thrown.get()) : List.of(), "Reported " + reported);
    }
  }

  @DataProvider
  public Object[][] ownIOFailures() {
    // The IO failure the handler wraps: a plain one, and two of the types a closed connection also produces.
    return new Object[][]{
        {new IOException("Bad read")},
        {new ConnectException("Connection refused")},
        {new EOFException("Bad file")}
    };
  }

  @Test(dataProvider = "ownIOFailures")
  public void wrappedIOException_whileClientIsConnected_callsExceptionHandler(IOException cause) throws Exception {
    // Use case: A handler that wraps an IO exception while its client is still there has failed on IO of its own,
    // whatever the type of that failure. The unexpected exception handler gets it and picks the status, the response is
    // written and the close is counted as an unexpected one.
    var thrown = new UncheckedIOException(cause);
    HTTPHandler handler = (_, _) -> {
      throw thrown;
    };

    var instrumenter = new ThreadSafeCountingInstrumenter();
    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var ignore = makeServer("http", handler, instrumenter)
        .withUnexpectedExceptionHandler(context -> {
          reported.add(context.getThrowable());
          context.setStatusCode(503);
        })
        .start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write(GetRequest.getBytes(StandardCharsets.US_ASCII));

      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertEquals(response, """
          HTTP/1.1 503 \r
          connection: close\r
          content-length: 0\r
          \r
          """);
      assertEquals(reported.size(), 1);
      assertSame(reported.getFirst(), thrown);
      assertEquals(instrumenter.getClosedConnections(), 1);
    }
  }

  @Test
  public void wrappedReadTimeout_whileClientIsConnected_callsExceptionHandler() throws Exception {
    // Use case: A handler whose read of the body times out on a client that stopped sending but is still connected has
    // somebody to answer. The wrapped timeout is reported, and the client gets the status the unexpected exception
    // handler picks.
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, _) -> {
      try {
        req.getBodyBytes();
      } catch (BodyException e) {
        thrown.set(e);
        throw e;
      }
    };

    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var ignore = makeServer("http", handler)
        .withInitialReadTimeout(Duration.ofMillis(300))
        .withUnexpectedExceptionHandler(context -> {
          reported.add(context.getThrowable());
          context.setStatusCode(503);
        })
        .start(); var socket = makeClientSocket("http")) {
      // Send part of the declared body and keep the connection open.
      socket.setSoTimeout(10_000);
      socket.getOutputStream().write(UnfinishedPostRequest.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();

      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
      assertEquals(response, """
          HTTP/1.1 503 \r
          connection: close\r
          content-length: 0\r
          \r
          """);
      assertTrue(thrown.get().getCause() instanceof SocketTimeoutException, String.valueOf(thrown.get().getCause()));
      assertEquals(reported, List.of(thrown.get()));
    }
  }

  /**
   * Sends a request, resets the connection once the handler is running, and waits for the server to finish with the
   * connection.
   *
   * @param scheme        The scheme to connect with.
   * @param request       The request to send.
   * @param handlerThread Completed by the handler with the thread it runs on.
   * @param clientLeft    Counted down once the connection is reset.
   */
  private void leaveWhileHandling(String scheme, String request, CompletableFuture<Thread> handlerThread,
                                  CountDownLatch clientLeft) throws Exception {
    Thread thread;
    try (var socket = makeClientSocket(scheme)) {
      socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
      socket.getOutputStream().flush();
      thread = handlerThread.get(5, TimeUnit.SECONDS);

      // A close with no linger resets the connection, so the server's next read or write on it fails.
      socket.setSoLinger(true, 0);
    }

    clientLeft.countDown();
    assertTrue(thread.join(Duration.ofSeconds(10)), "The server never finished with the connection");
  }

  /**
   * Writes the response until a write fails, as a handler that streams its response does. Returns without failing if
   * no write fails in time.
   *
   * @param action     How the response is written: through its writer when the action names it, otherwise through its
   *                   output stream.
   * @param response   The response to write.
   * @param clientLeft Counted down once the client has reset the connection.
   * @throws IOException The failed write.
   */
  private void writeUntilFailure(String action, HTTPResponse response, CountDownLatch clientLeft) throws IOException {
    try {
      assertTrue(clientLeft.await(5, TimeUnit.SECONDS), "The client never left");
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }

    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    if (action.equals("writeWithWriter")) {
      Writer writer = response.getWriter();
      String content = "x".repeat(8192);
      while (System.nanoTime() < deadline) {
        writer.write(content);
        writer.flush();
      }
    } else {
      OutputStream out = response.getOutputStream();
      byte[] content = new byte[8192];
      while (System.nanoTime() < deadline) {
        out.write(content);
        out.flush();
      }
    }
  }
}
