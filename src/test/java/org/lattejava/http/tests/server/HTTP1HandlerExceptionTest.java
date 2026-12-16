/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import java.time.Duration;
import java.util.function.Function;
import java.util.logging.Handler;
import java.util.logging.LogRecord;

import static org.testng.Assert.*;

/**
 * A request handler that fails with an IO exception on HTTP/1.1. A failed read or write on a connection the client has
 * left is expected, whether the handler lets it propagate or has to wrap it. An IO failure of the handler's own, while
 * the client is still connected, is answered, and reported when it is wrapped.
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

  @DataProvider
  public Object[][] failuresAfterFailedWrite() {
    // What the handler throws once its write to the client has failed, built from that failed write, and whether it is
    // reported. The last two wrap the failed write in the deepest chain the server looks through and in one deeper.
    Function<IOException, RuntimeException> ownFailure = _ -> new IllegalStateException("Bad state");
    Function<IOException, RuntimeException> cyclicCauseChain = _ -> {
      var failure = new IllegalStateException("Bad state");
      failure.initCause(new IllegalArgumentException("Bad argument", failure));
      return failure;
    };
    Function<IOException, RuntimeException> ownWrappedIOFailure =
        _ -> new UncheckedIOException(new IOException("Bad read"));
    return new Object[][]{
        {"ownFailure", ownFailure, true},
        {"cyclicCauseChain", cyclicCauseChain, true},
        {"ownWrappedIOFailure", ownWrappedIOFailure, false},
        {"wrappedInsideTheDepthLimit", (Function<IOException, RuntimeException>) e -> wrap(e, 15), false},
        {"wrappedAtTheDepthLimit", (Function<IOException, RuntimeException>) e -> wrap(e, 16), true}
    };
  }

  @Test(dataProvider = "failuresAfterFailedWrite")
  public void failure_afterFailedWrite_reportsOnlyTheHandlersOwnFailure(
      String name, Function<IOException, RuntimeException> failure, boolean expectReported) throws Exception {
    // Use case: A handler that fails after its write to a client that has left failed has nobody to answer. A failure
    // that is or wraps an IO failure is what the client leaving causes and isn't reported, even when it is IO of the
    // handler's own, which the server can't tell apart. Anything else is reported: a failure with no IO failure in it,
    // one wrapped deeper than the server looks, and a cause chain that loops, where the search still ends.
    var clientLeft = new CountDownLatch(1);
    var handlerThread = new CompletableFuture<Thread>();
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (_, res) -> {
      handlerThread.complete(Thread.currentThread());
      try {
        writeUntilFailure("write", res, clientLeft);
      } catch (IOException e) {
        RuntimeException own = failure.apply(e);
        thrown.set(own);
        throw own;
      }
    };

    var instrumenter = new ThreadSafeCountingInstrumenter();
    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var ignore = makeServer("http", handler, instrumenter)
        .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()))
        .start()) {
      // Send the request, and reset the connection once the handler is running.
      leaveWhileHandling("http", GetRequest.getBytes(StandardCharsets.US_ASCII), handlerThread, clientLeft);

      // A reported failure closes the connection as an unexpected close. An expected one isn't counted.
      assertNotNull(thrown.get(), "The handler's write never failed");
      assertEquals(reported, expectReported ? List.of(thrown.get()) : List.of(), "Reported " + reported);
      assertEquals(instrumenter.getClosedConnections(), expectReported ? 1 : 0);
    }
  }

  @DataProvider
  public Object[][] ownIOFailuresPassedOn() {
    // The IO failure the handler lets propagate: a plain one, and the types a read or write on a connection that was
    // reset, closed or went quiet also throws.
    return new Object[][]{
        {new IOException("Bad read")},
        {new SocketException("Connection reset")},
        {new ConnectException("Connection refused")},
        {new SocketTimeoutException("Read timed out")}
    };
  }

  @Test(dataProvider = "ownIOFailuresPassedOn")
  public void ioException_whileClientIsConnected_respondsWithoutExceptionHandler(IOException thrown) throws Exception {
    // Use case: A handler that lets an IO exception propagate while its client is still there has failed on IO of its
    // own, whatever the type of that failure, and the client gets a server error. IO exceptions are expected, so the
    // unexpected exception handler isn't called, and the close is counted as an unexpected one.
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
          HTTP/1.1 500 \r
          connection: close\r
          content-length: 0\r
          \r
          """);
      assertEquals(reported, List.of(), "Reported " + reported);
      assertEquals(instrumenter.getClosedConnections(), 1);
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
        {"http", "closeBody", "unchecked"},
        {"https", "read", "unchecked"}
    };
  }

  @Test(dataProvider = "failuresAfterClientLeft")
  public void ioFailure_afterClientLeft_isNotReported(String scheme, String action, String passedOn) throws Exception {
    // Use case: A handler whose read or write fails because the client reset the connection has nobody to answer. The
    // failure is expected however it leaves the handler: the unexpected exception handler isn't called and the close
    // isn't counted as an unexpected one.
    var clientLeft = new CountDownLatch(1);
    var contentEncoding = new AtomicReference<String>();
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
        contentEncoding.set(res.getHeader(HTTPValues.Headers.ContentEncoding));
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
      leaveWhileHandling(scheme, request.getBytes(StandardCharsets.US_ASCII), handlerThread, clientLeft);

      // The handler failed on this connection's socket and passed the failure on in the expected shape. The reset
      // reaches a handler on a TLS connection as the same socket failure, since no close alert came first.
      Throwable failure = thrown.get();
      assertNotNull(failure, "The handler's read or write never failed");
      Throwable socketFailure = passedOn.equals("bare") ? failure : failure.getCause();
      assertTrue(socketFailure instanceof SocketException, String.valueOf(failure));

      if (!passedOn.equals("bare")) {
        assertSame(failure.getClass(), passedOn.equals("checked") ? IOException.class : UncheckedIOException.class);
      }

      // Only the compressed response was written through the compressor.
      assertEquals(contentEncoding.get(), action.equals("writeCompressed") ? HTTPValues.ContentEncodings.Gzip : null);

      // Nothing is reported, and the close is an expected one.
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

  @DataProvider
  public Object[][] readTimeouts() {
    // How the timeout leaves the handler, and the status the client gets: the server's own for an IO exception that
    // propagates, and the one the unexpected exception handler picks for a wrapped one.
    return new Object[][]{
        {"bare", 500},
        {"wrapped", 503}
    };
  }

  @Test(dataProvider = "readTimeouts", groups = "timeouts")
  public void readTimeout_whileClientIsConnected_isAnswered(String passedOn, int status) throws Exception {
    // Use case: A handler whose read of the body times out on a client that stopped sending but is still connected has
    // somebody to answer. The client gets a server error however the timeout leaves the handler, and a wrapped timeout
    // is also reported, as any wrapped IO failure is.
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, _) -> {
      try {
        if (passedOn.equals("bare")) {
          req.getInputStream().readAllBytes();
        } else {
          req.getBodyBytes();
        }
      } catch (BodyException | SocketTimeoutException e) {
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
          HTTP/1.1 {{status}} \r
          connection: close\r
          content-length: 0\r
          \r
          """.replace("{{status}}", String.valueOf(status)));

      // The handler's read timed out and left it in the expected shape. Only the wrapped timeout is reported.
      boolean bare = passedOn.equals("bare");
      Throwable timeout = bare ? thrown.get() : thrown.get().getCause();
      assertTrue(timeout instanceof SocketTimeoutException, String.valueOf(thrown.get()));
      assertEquals(reported, bare ? List.of() : List.of(thrown.get()), "Reported " + reported);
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
      leaveWhileHandling("http", GetRequest.getBytes(StandardCharsets.US_ASCII), handlerThread, clientLeft);

      assertEquals(errors, List.of(), "Logged " + errors);
    } finally {
      serverLogger.removeHandler(capture);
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

  /**
   * @param e        The failure to wrap.
   * @param wrappers The number of exceptions to wrap around it.
   * @return The outermost wrapping exception.
   */
  private RuntimeException wrap(IOException e, int wrappers) {
    RuntimeException failure = new UncheckedIOException(e);
    for (int i = 1; i < wrappers; i++) {
      failure = new IllegalStateException("Bad state", failure);
    }

    return failure;
  }

  /**
   * Writes the response until a write fails, as a handler that streams its response does. Returns without failing if
   * no write fails in time.
   *
   * @param action     How the response is written: compressed or through its writer when the action names it,
   *                   otherwise through its output stream.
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

    // Compression is set either way, so the rows don't depend on the server's default.
    response.setCompress(action.equals("writeCompressed"));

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
