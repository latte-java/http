/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;

import java.time.Duration;

import org.lattejava.http.Cookie;
import org.lattejava.http.server.internal.h2.*;
import org.testng.annotations.*;

import static org.testng.Assert.*;

/**
 * A request handler that throws on HTTP/2. Unlike HTTP/1.1, which answers and closes the connection, HTTP/2 answers or
 * resets only the affected stream and keeps the connection open.
 */
public class HTTP2HandlerExceptionTest extends BaseHTTP2RawTest {
  private static final int INTERNAL_ERROR = 0x2;

  @DataProvider
  public Object[][] failures() {
    // A processing exception that carries its own status, and an unexpected exception.
    return new Object[][]{
        {new UnprocessableContentException("Bad content"), "422"},
        {new IllegalStateException("Bad state"), "500"}
    };
  }

  @Test(dataProvider = "failures")
  public void errorResponse_dropsWhatTheHandlerSet(RuntimeException failure, String status) throws Exception {
    // Use case: A handler that sets headers, a cookie, a content length and a trailer, writes content that isn't sent
    // yet, and then throws gets an empty error response that carries only the status, as on HTTP/1.1.
    HTTPHandler handler = (_, res) -> {
      res.setHeader("X-Custom", "value");
      res.setHeader(HTTPValues.Headers.ContentEncoding, HTTPValues.ContentEncodings.Gzip);
      res.setContentLength(100);
      res.addCookie(new Cookie("session", "abc"));
      res.addTrailer("x-checksum", "abc");
      res.getWriter().write("content");
      throw failure;
    };

    try (var server = makeH2CServer(handler).start(); var socket = openH2CConnection(server.getActualPort())) {
      Response response = get(socket, new HPACKDecoder(new HPACKDynamicTable(4096)), 1);

      assertEquals(response.headerBlocks, List.of(Map.of(":status", status)));
      assertEquals(response.dataLength, 0);
      assertTrue(response.endStream);
      assertEquals(response.resetCode, -1);
    }
  }

  @DataProvider
  public Object[][] completedResponses() {
    // Whether the client had ended the request, and the RST_STREAM code expected after the response (-1 for none).
    return new Object[][]{
        {true, -1},
        {false, 0x0 /* NO_ERROR */}
    };
  }

  @Test(dataProvider = "completedResponses")
  public void failure_afterResponseCompleted_sendsNoErrorReset(boolean requestEnded, int expectedReset) throws Exception {
    // Use case: A handler that finishes its response and then throws has sent the client a whole response, so the
    // stream is never reset with an error. Nothing follows when the request had ended, and a reset with no error stops
    // the upload when it had not. The failure is still reported.
    var reported = new AtomicInteger();
    var handlerThread = new CompletableFuture<Thread>();
    HTTPHandler handler = (_, res) -> {
      handlerThread.complete(Thread.currentThread());
      res.setStatus(200);
      res.getOutputStream().write("complete".getBytes(StandardCharsets.UTF_8));
      res.getOutputStream().close();
      throw new IllegalStateException("Bad state");
    };

    try (var server = makeH2CServer(handler).withUnexpectedExceptionHandler(_ -> reported.incrementAndGet()).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();
      var in = socket.getInputStream();

      // Send the request, ended or left open, and read the complete response.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, requestEnded ? 0x4 | 0x1 : 0x4, 1);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      awaitFrame(in, 0x0 /* DATA */, 0x1 /* END_STREAM */);

      // Wait for the server to finish with the failed handler, then look at what followed the response.
      assertTrue(handlerThread.get(5, TimeUnit.SECONDS).join(Duration.ofSeconds(5)), "The handler never completed");
      byte[] reset = framesBeforePingAck(socket, 1).get(0x3 /* RST_STREAM */);
      assertEquals(reset != null ? ByteBuffer.wrap(reset).getInt() : -1, expectedReset);
      assertEquals(reported.get(), 1);
    }
  }

  @DataProvider
  public Object[][] failuresAfterClientLeft() {
    // Whether the client closes the connection or only resets the stream, and whether the handler's failure is the
    // failed read of the body, wrapped, or a failure of its own.
    return new Object[][]{
        {false, true},
        {false, false},
        {true, true},
        {true, false}
    };
  }

  @Test(dataProvider = "failuresAfterClientLeft")
  public void failure_afterClientLeft_reportsOnlyTheHandlersOwnFailure(boolean closesConnection, boolean readFailure) throws Exception {
    // Use case: A handler that fails after the client reset its stream or closed the connection has nobody to answer. A
    // failed read of the body is what the client leaving causes and is not reported, wrapped or not. A failure of the
    // handler's own still reaches the unexpected exception handler.
    var thrown = new IllegalStateException("Bad state");
    var handlerThread = new CompletableFuture<Thread>();
    HTTPHandler handler = (req, _) -> {
      handlerThread.complete(Thread.currentThread());
      if (readFailure) {
        req.getBodyBytes();
      }

      try {
        req.getInputStream().readAllBytes();
      } catch (IOException e) {
        throw thrown;
      }
    };

    var contexts = new CopyOnWriteArrayList<ExceptionHandlerContext>();
    try (var server = makeH2CServer(handler).withUnexpectedExceptionHandler(contexts::add).start();
         var socket = openH2CConnection(server.getActualPort())) {
      socket.setSoTimeout(5_000);
      var out = socket.getOutputStream();

      // Open a request with a body still to come, and leave once the handler is running.
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */, 1);
      out.write(MINIMAL_HPACK_GET);
      out.flush();
      Thread thread = handlerThread.get(5, TimeUnit.SECONDS);
      if (closesConnection) {
        socket.close();
      } else {
        writeFrameHeader(out, 4, 0x3 /* RST_STREAM */, 0, 1);
        out.write(new byte[]{0, 0, 0, 0x8 /* CANCEL */});
        out.flush();
      }

      // The handler fails on the read the client ended.
      assertTrue(thread.join(Duration.ofSeconds(5)), "The handler never completed");
      if (readFailure) {
        assertEquals(contexts.size(), 0);
      } else {
        assertEquals(contexts.size(), 1);
        assertSame(contexts.getFirst().getThrowable(), thrown);
      }

      // A stream the client reset is not answered, with a response or with another reset.
      if (!closesConnection) {
        assertEquals(framesBeforePingAck(socket, 1).keySet(), Set.of());
      }
    }
  }

  @Test
  public void ioException_afterResponseCommitted_resetsStreamWithoutExceptionHandler() throws Exception {
    // Use case: A handler that flushes part of its response and then throws an IO exception gets its stream reset.
    // IO exceptions are expected, so the unexpected exception handler isn't called, as on HTTP/1.1.
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.getOutputStream().write("partial".getBytes(StandardCharsets.UTF_8));
      res.getOutputStream().flush();
      throw new IOException("Bad read");
    };

    var called = new AtomicBoolean();
    try (var server = makeH2CServer(handler).withUnexpectedExceptionHandler(_ -> called.set(true)).start();
         var socket = openH2CConnection(server.getActualPort())) {
      Response response = get(socket, new HPACKDecoder(new HPACKDynamicTable(4096)), 1);

      assertEquals(response.headerBlocks.size(), 1);
      assertEquals(response.header(":status"), "200");
      assertEquals(response.resetCode, INTERNAL_ERROR);
      assertFalse(called.get());
    }
  }

  @DataProvider
  public Object[][] ioFailures() {
    // The IO failure the handler lets propagate: a plain one, and the types a failed read or write on a socket throws.
    return new Object[][]{
        {new IOException("Bad read")},
        {new SocketException("Connection reset")},
        {new ConnectException("Connection refused")},
        {new SocketTimeoutException("Read timed out")}
    };
  }

  @Test(dataProvider = "ioFailures")
  public void ioException_respondsWithoutExceptionHandler(IOException thrown) throws Exception {
    // Use case: A handler that throws an IO exception of any type is answered with a server error. IO exceptions are
    // expected, so the unexpected exception handler isn't called and can't change the status, as on HTTP/1.1.
    HTTPHandler handler = (_, _) -> {
      throw thrown;
    };

    var called = new AtomicBoolean();
    try (var server = makeH2CServer(handler).withUnexpectedExceptionHandler(context -> {
      called.set(true);
      context.setStatusCode(503);
    }).start(); var socket = openH2CConnection(server.getActualPort())) {
      Response response = get(socket, new HPACKDecoder(new HPACKDynamicTable(4096)), 1);

      assertEquals(response.header(":status"), "500");
      assertEquals(response.dataLength, 0);
      assertTrue(response.endStream);
      assertEquals(response.resetCode, -1);
      assertFalse(called.get());
    }
  }

  @Test
  public void processingException_afterResponseCommitted_resetsStream() throws Exception {
    // Use case: A handler that writes part of its response and then throws a processing exception gets its stream
    // reset. No second response header block is sent on the stream.
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.getOutputStream().write("partial".getBytes(StandardCharsets.UTF_8));
      throw new UnprocessableContentException("Bad content");
    };

    try (var server = makeH2CServer(handler).start(); var socket = openH2CConnection(server.getActualPort())) {
      Response response = get(socket, new HPACKDecoder(new HPACKDynamicTable(4096)), 1);

      assertEquals(response.headerBlocks.size(), 1);
      assertEquals(response.header(":status"), "200");
      assertEquals(response.resetCode, INTERNAL_ERROR);
    }
  }

  @Test
  public void unexpectedError_respondsAndCallsExceptionHandler() throws Exception {
    // Use case: A handler that fails with an Error, not an Exception, is treated like any other unexpected failure: the
    // unexpected exception handler gets it and the stream is answered with a server error, as on HTTP/1.1.
    var thrown = new StackOverflowError("Too deep");
    HTTPHandler handler = (_, _) -> {
      throw thrown;
    };

    var observed = new AtomicReference<Throwable>();
    try (var server = makeH2CServer(handler).withUnexpectedExceptionHandler(context -> observed.set(context.getThrowable())).start();
         var socket = openH2CConnection(server.getActualPort())) {
      Response response = get(socket, new HPACKDecoder(new HPACKDynamicTable(4096)), 1);

      assertEquals(response.header(":status"), "500");
      assertEquals(response.dataLength, 0);
      assertTrue(response.endStream);
      assertEquals(response.resetCode, -1);
      assertSame(observed.get(), thrown);
    }
  }

  @Test
  public void unexpectedException_afterResponseCommitted_resetsStream() throws Exception {
    // Use case: A handler that flushes part of its response and then throws has the exception reported to the
    // unexpected exception handler, and its stream is reset because the status can no longer change.
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      res.getOutputStream().write("partial".getBytes(StandardCharsets.UTF_8));
      res.getOutputStream().flush();
      throw new IllegalStateException("Bad state");
    };

    var observed = new AtomicReference<ExceptionHandlerContext>();
    try (var server = makeH2CServer(handler).withUnexpectedExceptionHandler(context -> {
      observed.set(context);
      context.setStatusCode(503);
    }).start(); var socket = openH2CConnection(server.getActualPort())) {
      Response response = get(socket, new HPACKDecoder(new HPACKDynamicTable(4096)), 1);

      assertEquals(response.headerBlocks.size(), 1);
      assertEquals(response.header(":status"), "200");
      assertEquals(response.resetCode, INTERNAL_ERROR);
      assertEquals(observed.get().getThrowable().getMessage(), "Bad state");
    }
  }

  @Test
  public void unexpectedException_exceptionHandlerSetsStatus() throws Exception {
    // Use case: The unexpected exception handler is called once with the thrown exception and the request, and the
    // status it sets replaces the default on the error response. The same connection still serves the next stream.
    var thrown = new IllegalStateException("Bad state");
    var calls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      if (calls.incrementAndGet() == 1) {
        throw thrown;
      }
      res.setStatus(200);
    };

    var contexts = new CopyOnWriteArrayList<ExceptionHandlerContext>();
    var initialStatus = new AtomicInteger();
    try (var server = makeH2CServer(handler).withUnexpectedExceptionHandler(context -> {
      initialStatus.set(context.getStatusCode());
      contexts.add(context);
      context.setStatusCode(503);
    }).start(); var socket = openH2CConnection(server.getActualPort())) {
      var decoder = new HPACKDecoder(new HPACKDynamicTable(4096));

      // The first stream's handler throws and is answered with the status the exception handler chose.
      Response failed = get(socket, decoder, 1);
      assertEquals(failed.header(":status"), "503");
      assertEquals(failed.dataLength, 0);
      assertTrue(failed.endStream);
      assertEquals(failed.resetCode, -1);

      // The exception handler saw the failure once.
      assertEquals(contexts.size(), 1);
      assertEquals(initialStatus.get(), 500);
      assertSame(contexts.getFirst().getThrowable(), thrown);
      assertEquals(contexts.getFirst().getRequest().getPath(), "/");

      // A second stream on the same connection still gets a response.
      Response next = get(socket, decoder, 3);
      assertEquals(next.header(":status"), "200");
      assertEquals(contexts.size(), 1);
    }
  }

  @Test
  public void unexpectedException_exceptionHandlerThrows() throws Exception {
    // Use case: When the unexpected exception handler itself throws, that failure is swallowed and the stream still
    // gets the default server error status.
    HTTPHandler handler = (_, _) -> {
      throw new IllegalStateException("Bad state");
    };

    var called = new AtomicBoolean();
    try (var server = makeH2CServer(handler).withUnexpectedExceptionHandler(_ -> {
      called.set(true);
      throw new IllegalArgumentException("Exception handler failure");
    }).start(); var socket = openH2CConnection(server.getActualPort())) {
      Response response = get(socket, new HPACKDecoder(new HPACKDynamicTable(4096)), 1);

      assertEquals(response.header(":status"), "500");
      assertTrue(response.endStream);
      assertEquals(response.resetCode, -1);
      assertTrue(called.get());
    }
  }

  @Test
  public void unexpectedException_respondsAndKeepsConnection() throws Exception {
    // Use case: A handler that throws on HTTP/2 is answered with a server error on its stream, and the same connection
    // still serves the next stream.
    var calls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      if (calls.incrementAndGet() == 1) {
        throw new IllegalStateException("Bad state");
      }
      res.setStatus(200);
    };

    try (var server = makeH2CServer(handler).start(); var socket = openH2CConnection(server.getActualPort())) {
      var decoder = new HPACKDecoder(new HPACKDynamicTable(4096));

      // The first stream's handler throws.
      Response failed = get(socket, decoder, 1);
      assertEquals(failed.header(":status"), "500");
      assertEquals(failed.dataLength, 0);
      assertTrue(failed.endStream);
      assertEquals(failed.resetCode, -1);

      // A second stream on the same connection still gets a response.
      Response next = get(socket, decoder, 3);
      assertEquals(next.header(":status"), "200");
      assertEquals(calls.get(), 2);
    }
  }

  @Test
  public void wrappedIOException_whileClientIsConnected_callsExceptionHandler() throws Exception {
    // Use case: A handler that wraps an IO exception while its client is still there has failed on IO of its own, so
    // the unexpected exception handler gets it and picks the status, as on HTTP/1.1.
    var thrown = new UncheckedIOException(new IOException("Bad read"));
    HTTPHandler handler = (_, _) -> {
      throw thrown;
    };

    var observed = new AtomicReference<Throwable>();
    try (var server = makeH2CServer(handler).withUnexpectedExceptionHandler(context -> {
      observed.set(context.getThrowable());
      context.setStatusCode(503);
    }).start(); var socket = openH2CConnection(server.getActualPort())) {
      Response response = get(socket, new HPACKDecoder(new HPACKDynamicTable(4096)), 1);

      assertEquals(response.header(":status"), "503");
      assertTrue(response.endStream);
      assertEquals(response.resetCode, -1);
      assertSame(observed.get(), thrown);
    }
  }

  /**
   * Sends a PING and reads up to its answer, so every frame the server sent before it has been read.
   *
   * @return The payload of the last frame of each type read on the given stream, by frame type.
   */
  private Map<Integer, byte[]> framesBeforePingAck(Socket socket, int streamId) throws Exception {
    var out = socket.getOutputStream();
    writeFrameHeader(out, 8, 0x6 /* PING */, 0, 0);
    out.write(new byte[8]);
    out.flush();

    var in = socket.getInputStream();
    Map<Integer, byte[]> frames = new HashMap<>();
    while (true) {
      int[] frame = readFrameHeader(in);
      byte[] payload = in.readNBytes(frame[3]);
      if (frame[0] == 0x6 && (frame[1] & 0x1) != 0) {
        return frames;
      }

      if (frame[2] == streamId) {
        frames.put(frame[0], payload);
      }
    }
  }

  /**
   * Sends a bodyless GET on the given stream and reads frames until that stream ends or is reset.
   */
  private Response get(Socket socket, HPACKDecoder decoder, int streamId) throws Exception {
    socket.setSoTimeout(5_000);
    var out = socket.getOutputStream();
    writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1, 0x4 | 0x1, streamId); // HEADERS, END_HEADERS | END_STREAM
    out.write(MINIMAL_HPACK_GET);
    out.flush();

    var in = socket.getInputStream();
    var response = new Response();
    while (!response.endStream && response.resetCode == -1) {
      int[] frame = readFrameHeader(in);
      byte[] payload = in.readNBytes(frame[3]);
      if (frame[0] == 0x7) {
        fail("Unexpected GOAWAY with error code [" + goawayErrorCode(payload) + "]");
      }

      if (frame[2] != streamId) {
        continue;
      }

      if (frame[0] == 0x1) { // HEADERS
        Map<String, String> block = new LinkedHashMap<>();
        for (var field : decoder.decode(payload)) {
          block.put(field.name(), field.value());
        }
        response.headerBlocks.add(block);
      } else if (frame[0] == 0x0) { // DATA
        response.dataLength += payload.length;
      } else if (frame[0] == 0x3) { // RST_STREAM
        response.resetCode = ByteBuffer.wrap(payload).getInt();
      }

      response.endStream = (frame[0] == 0x0 || frame[0] == 0x1) && (frame[1] & 0x1) != 0;
    }

    return response;
  }

  private HTTPServer makeH2CServer(HTTPHandler handler) {
    return new HTTPServer().withHandler(handler)
                           .withProcessingTimeoutDuration(Duration.ofSeconds(10))
                           .withListener(sniffListener())
                           .withSendDateHeader(false);
  }

  private static class Response {
    public final List<Map<String, String>> headerBlocks = new ArrayList<>();

    public int dataLength;

    public boolean endStream;

    public int resetCode = -1;

    public String header(String name) {
      return headerBlocks.getFirst().get(name);
    }
  }
}
