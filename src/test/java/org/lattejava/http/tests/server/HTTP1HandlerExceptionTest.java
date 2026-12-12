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
  private static final String GetRequest = """
      GET / HTTP/1.1\r
      Host: localhost\r
      \r
      """;

  // A request that declares more body than it sends, so a handler that reads the body waits on the client.
  private static final String UnfinishedPostRequest = """
      POST / HTTP/1.1\r
      Host: localhost\r
      Content-Length: 100\r
      \r
      """ + "x".repeat(50);

  @DataProvider
  public Object[][] failuresAfterClientLeft() {
    // What the handler is doing on the connection when the client leaves, and how the failure leaves the handler: as it
    // was thrown, wrapped by the handler in an unchecked exception, or wrapped by the request method that reads the
    // whole body.
    return new Object[][]{
        {"write", "bare"},
        {"write", "wrapped"},
        {"read", "bare"},
        {"read", "wrapped"},
        {"read", "bodyBytes"}
    };
  }

  @Test(dataProvider = "failuresAfterClientLeft")
  public void ioFailure_afterClientLeft_isNotReported(String operation, String passedOn) throws Exception {
    // Use case: A handler whose read or write fails because the client reset the connection has nobody to answer. The
    // failure is expected however it leaves the handler: the unexpected exception handler isn't called and the close
    // isn't counted as an unexpected one.
    var clientLeft = new CountDownLatch(1);
    var handlerThread = new CompletableFuture<Thread>();
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, res) -> {
      handlerThread.complete(Thread.currentThread());
      try {
        if (operation.equals("write")) {
          writeUntilFailure(res, clientLeft);
        } else if (passedOn.equals("bodyBytes")) {
          req.getBodyBytes();
        } else {
          req.getInputStream().readAllBytes();
        }
      } catch (IOException e) {
        Exception failure = passedOn.equals("wrapped") ? new UncheckedIOException(e) : e;
        thrown.set(failure);
        throw failure;
      } catch (BodyException e) {
        thrown.set(e);
        throw e;
      }
    };

    var instrumenter = new ThreadSafeCountingInstrumenter();
    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var ignore = makeServer("http", handler, instrumenter)
        .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()))
        .start()) {
      // Send the request, and reset the connection once the handler is running.
      leaveWhileHandling(operation.equals("write") ? GetRequest : UnfinishedPostRequest, handlerThread, clientLeft);

      // The handler failed on this connection's socket, and passed the failure on in the expected shape.
      Throwable failure = thrown.get();
      assertNotNull(failure, "The handler's read or write never failed");
      Throwable socketFailure = passedOn.equals("bare") ? failure : failure.getCause();
      assertTrue(socketFailure instanceof SocketException, String.valueOf(failure));
      Class<?> expectedType = switch (passedOn) {
        case "wrapped" -> UncheckedIOException.class;
        case "bodyBytes" -> BodyException.class;
        default -> socketFailure.getClass();
      };
      assertSame(failure.getClass(), expectedType);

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
        writeUntilFailure(res, clientLeft);
      } catch (IOException e) {
        throw thrown;
      }
    };

    var reported = new CopyOnWriteArrayList<Throwable>();
    try (var ignore = makeServer("http", handler)
        .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()))
        .start()) {
      // Send the request, and reset the connection once the handler is running.
      leaveWhileHandling(GetRequest, handlerThread, clientLeft);

      assertEquals(reported.size(), 1);
      assertSame(reported.getFirst(), thrown);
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
  public void wrappedIOException_afterClientLeft_isNotLoggedAsError() throws Exception {
    // Use case: With the default unexpected exception handler, a handler that wraps the failed write to a client that
    // has left produces no error in the server's log.
    var clientLeft = new CountDownLatch(1);
    var handlerThread = new CompletableFuture<Thread>();
    HTTPHandler handler = (_, res) -> {
      handlerThread.complete(Thread.currentThread());
      try {
        writeUntilFailure(res, clientLeft);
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
      leaveWhileHandling(GetRequest, handlerThread, clientLeft);

      assertEquals(errors, List.of(), "Logged " + errors);
    } finally {
      serverLogger.removeHandler(capture);
    }
  }

  /**
   * Sends a request, resets the connection once the handler is running, and waits for the server to finish with the
   * connection.
   *
   * @param request       The request to send.
   * @param handlerThread Completed by the handler with the thread it runs on.
   * @param clientLeft    Counted down once the connection is reset.
   */
  private void leaveWhileHandling(String request, CompletableFuture<Thread> handlerThread, CountDownLatch clientLeft)
      throws Exception {
    Thread thread;
    try (var socket = makeClientSocket("http")) {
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
   * @param response   The response to write.
   * @param clientLeft Counted down once the client has reset the connection.
   * @throws IOException The failed write.
   */
  private void writeUntilFailure(HTTPResponse response, CountDownLatch clientLeft) throws IOException {
    try {
      assertTrue(clientLeft.await(5, TimeUnit.SECONDS), "The client never left");
    } catch (InterruptedException e) {
      throw new AssertionError(e);
    }

    OutputStream out = response.getOutputStream();
    byte[] content = new byte[8192];
    long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
    while (System.nanoTime() < deadline) {
      out.write(content);
      out.flush();
    }
  }
}
