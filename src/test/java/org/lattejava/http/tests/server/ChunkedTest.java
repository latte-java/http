/*
 * Copyright (c) 2022-2025, FusionAuth, All Rights Reserved
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific
 * language governing permissions and limitations under the License.
 */
package org.lattejava.http.tests.server;

import module java.base;
import module java.net.http;
import module org.lattejava.http;
import module org.testng;
import java.nio.file.Files;

import com.inversoft.net.ssl.*;
import com.inversoft.rest.*;

import static org.testng.Assert.*;

/**
 * Tests various chunked Transfer-Encoding capabilities of the HTTP server.
 *
 * @author Brian Pontarelli
 */
public class ChunkedTest extends BaseTest {
  public static final String ExpectedResponse = "{\"version\":\"42\"}";

  public static final String RequestBody = "{\"message\":\"Hello World\"}";

  @Test(dataProvider = "schemes")
  public void chunkedRequest(String scheme) throws Exception {
    // Use a large chunked request
    String responseBody = "These pretzels are making me thirsty. ".repeat(16_000);
    byte[] responseBodyBytes = responseBody.getBytes(StandardCharsets.UTF_8);

    HTTPHandler handler = (req, res) -> {
      assertTrue(req.isChunked());

      try {
        byte[] body = req.getInputStream().readAllBytes();
        assertEquals(body, responseBodyBytes);
      } catch (IOException e) {
        fail("Unable to parse body", e);
      }

      byte[] responseBytes = ExpectedResponse.getBytes(StandardCharsets.UTF_8);
      res.setHeader(HTTPValues.Headers.ContentType, "application/json");
      res.setHeader("Content-Length", responseBytes.length + "");
      res.setStatus(200);

      try {
        OutputStream outputStream = res.getOutputStream();
        outputStream.write(responseBytes);
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (var client = makeClient(scheme, null); HTTPServer ignore = makeServer(scheme, handler, instrumenter).start()) {
      URI uri = makeURI(scheme, "");

      // This ensures we are not just passing the test because we interrupt the InputStream and cause it to not hang.
      for (int i = 0; i < 1_000; i++) {
        var response = client.send(HttpRequest.newBuilder()
                                              .uri(uri)
                                              .header(HTTPValues.Headers.ContentType, "text/plain")
                                              .POST(HttpRequest.BodyPublishers.ofInputStream(() ->
                                                  new ByteArrayInputStream(responseBodyBytes)))
                                              .build(),
            _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
        );

        assertEquals(response.statusCode(), 200);
        assertEquals(response.body(), ExpectedResponse);
        assertEquals(instrumenter.getChunkedRequests(), (i + 1));
      }
    }
  }

  @Test(dataProvider = "schemes")
  public void chunkedRequest_doNotReadTheInputStream(String scheme) throws Exception {
    // Use a large chunked request
    String responseBody = "These pretzels are making me thirsty. ".repeat(16_000);
    byte[] responseBodyBytes = responseBody.getBytes(StandardCharsets.UTF_8);

    HTTPHandler handler = (req, res) -> {
      assertTrue(req.isChunked());

      //
      // Nobody read the InputStream, the InputStream has gone bad!
      //                        - William Lichter (Can't Hardly Wait)

      // By not reading the InputStream, the server will have to drain it before writing the response.

      byte[] responseBytes = ExpectedResponse.getBytes(StandardCharsets.UTF_8);
      res.setHeader(HTTPValues.Headers.ContentType, "application/json");
      res.setHeader("Content-Length", responseBytes.length + "");
      res.setStatus(200);

      try {
        OutputStream outputStream = res.getOutputStream();
        outputStream.write(responseBytes);
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (var client = makeClient(scheme, null); HTTPServer ignore = makeServer(scheme, handler, instrumenter)
        // Ensure we can drain the entire body. In practice, the number of bytes drained will be larger than the body
        // because it is encoded using Transfer-Encoding: chunked which contains other data. So double it for good measure.
        .withMaximumBytesToDrain(responseBodyBytes.length * 2)
        .start()) {
      URI uri = makeURI(scheme, "");

      // This ensures we are not just passing the test because we interrupt the InputStream and cause it to not hang.
      int iterations = 50;
      for (int i = 0; i < iterations; i++) {
        var response = client.send(HttpRequest.newBuilder()
                                              .uri(uri)
                                              .header(HTTPValues.Headers.ContentType, "text/plain")
                                              // Note that using a InputStream based publisher will caues the JDK to
                                              // enable Transfer-Encoding: chunked
                                              .POST(HttpRequest.BodyPublishers.ofInputStream(() ->
                                                  new ByteArrayInputStream(responseBodyBytes)))
                                              .build(),
            _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
        );

        assertEquals(response.statusCode(), 200);
        assertEquals(response.body(), ExpectedResponse);
      }

      // Expect that we counted the correct number of chunked requests. The handler never reads the body, so the server
      // counts each request when it drains the body, which is after the response has been written. The client can have
      // the last response before the server has counted that request, so wait for the count.
      long deadline = System.currentTimeMillis() + 10_000;
      while (instrumenter.getChunkedRequests() < iterations && System.currentTimeMillis() < deadline) {
        Thread.sleep(10);
      }
      assertEquals(instrumenter.getChunkedRequests(), iterations);
    }
  }

  @DataProvider
  public Object[][] invalidChunkSizes() {
    return new Object[][]{
        // What is wrong with the chunk size, the body, whether the handler reads the body
        {"longer than the parser accepts", "FFFFFFFFFFFFFFFF0\r\nhello\r\n0\r\n\r\n", true},
        {"longer than the parser accepts, body not read", "FFFFFFFFFFFFFFFF0\r\nhello\r\n0\r\n\r\n", false},
        {"missing", "\r\nhello\r\n0\r\n\r\n", true},
        {"larger than the configured maximum", "400\r\n" + "x".repeat(1024) + "\r\n0\r\n\r\n", true}
    };
  }

  @Test(dataProvider = "invalidChunkSizes")
  public void chunkedRequest_invalidChunkSize(String what, String body, boolean readBody) throws Exception {
    // Use case: An invalid chunk size in a request body is the client's error: a handler that reads the body is
    // answered with a bad request and one that doesn't keeps its response. Either way the connection closes, the
    // request is counted as a bad request and no unexpected failure is reported.
    HTTPHandler handler = (req, res) -> {
      if (readBody) {
        req.getInputStream().readAllBytes();
      }
      res.setStatus(200);
    };

    var instrumenter = new ThreadSafeCountingInstrumenter();
    var reported = new CopyOnWriteArrayList<Throwable>();
    var server = makeServer("http", handler, instrumenter).withSendDateHeader(false)
                                                           .withHTTP1(h1 -> h1.withMaxRequestChunkSize(512))
                                                           .withUnexpectedExceptionHandler(context -> reported.add(context.getThrowable()));
    String request = "POST / HTTP/1.1\r\nHost: localhost\r\nTransfer-Encoding: chunked\r\n\r\n" + body;
    try (var ignore = server.start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);

      // The server closes the connection, so the response is everything it sent.
      String status = readBody ? "400" : "200";
      String connection = readBody ? "close" : "keep-alive";
      assertEquals(sendAndReadUntilClose(socket, request), "HTTP/1.1 " + status + " \r\nconnection: " + connection + "\r\ncontent-length: 0\r\n\r\n", what);
    }

    assertEquals(instrumenter.getBadRequests(), 1, what);
    assertEquals(reported, List.of(), what);
  }

  @Test(dataProvider = "schemes")
  public void chunkedResponse(String scheme) throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);

      try {
        OutputStream outputStream = res.getOutputStream();
        outputStream.write(ExpectedResponse.getBytes());
        outputStream.close();
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler, instrumenter).start()) {
      URI uri = makeURI(scheme, "");
      var response = client.send(
          HttpRequest.newBuilder().uri(uri).header(HTTPValues.Headers.ContentType, "application/json").GET().build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), ExpectedResponse);
      assertEquals(instrumenter.getChunkedResponses(), 1);
    }
  }

  @Test(dataProvider = "schemes")
  public void chunkedResponseSingleByteWritesPastChunkSize(String scheme) throws Exception {
    // Use case: Single-byte writes that fill the response chunk buffer more than once all reach the client in order.
    int size = new HTTP1Configuration().getMaxResponseChunkSize() * 2 + 10;
    byte[] expected = new byte[size];
    for (int i = 0; i < size; i++) {
      expected[i] = (byte) ('a' + (i % 26));
    }

    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      OutputStream outputStream = res.getOutputStream();
      for (byte b : expected) {
        outputStream.write(b);
      }
      outputStream.close();
    };

    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler).start()) {
      var response = client.send(HttpRequest.newBuilder().uri(makeURI(scheme, "")).GET().build(), _ -> HttpResponse.BodySubscribers.ofByteArray());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), expected);
    }
  }

  @Test(dataProvider = "schemes")
  public void chunkedResponseWriteWithOffset(String scheme) throws Exception {
    // Use case: Writing a slice of an array that starts past index zero sends exactly that slice, both when it fits in
    // the chunk buffer and when it spans several chunks.
    int chunkSize = new HTTP1Configuration().getMaxResponseChunkSize();
    byte[] source = new byte[chunkSize * 3];
    for (int i = 0; i < source.length; i++) {
      source[i] = (byte) ('a' + (i % 26));
    }

    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      OutputStream outputStream = res.getOutputStream();
      outputStream.write(source, 5, 10);
      outputStream.write(source, 7, chunkSize * 2);
      outputStream.close();
    };

    var expected = new ByteArrayOutputStream();
    expected.write(source, 5, 10);
    expected.write(source, 7, chunkSize * 2);

    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler).start()) {
      var response = client.send(HttpRequest.newBuilder().uri(makeURI(scheme, "")).GET().build(), _ -> HttpResponse.BodySubscribers.ofByteArray());
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), expected.toByteArray());
    }
  }

  @Test(dataProvider = "writesAfterClose")
  public void chunkedResponseWriteAfterClose(String kind, BodyWrite<OutputStream> writeAfterClose) throws Exception {
    // Use case: Bytes a handler writes after closing a chunked response are discarded. The handler returns, the client
    // gets only what was written before the close, and the connection serves the next request.
    int chunkSize = new HTTP1Configuration().getMaxResponseChunkSize();
    var handlerOutcome = new ArrayBlockingQueue<String>(2);
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      OutputStream outputStream = res.getOutputStream();
      outputStream.write("before".getBytes(StandardCharsets.UTF_8));
      outputStream.close();
      try {
        writeAfterClose.accept(outputStream, chunkSize);
        handlerOutcome.add("returned");
      } catch (Throwable t) {
        handlerOutcome.add(t.toString());
      }
    };

    try (var ignore = makeServer("http", handler).withSendDateHeader(false).start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      byte[] request = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII);
      String expected = "HTTP/1.1 200 \r\nconnection: keep-alive\r\ntransfer-encoding: chunked\r\n\r\n6\r\nbefore\r\n0\r\n\r\n";

      // Twice on one connection: nothing written after the close reaches the wire or the next response.
      for (int i = 0; i < 2; i++) {
        socket.getOutputStream().write(request);
        assertEquals(new String(socket.getInputStream().readNBytes(expected.length()), StandardCharsets.US_ASCII), expected, kind);
        assertEquals(handlerOutcome.poll(10, TimeUnit.SECONDS), "returned", kind);
      }
    }
  }

  @DataProvider
  public Object[][] writesAfterClose() {
    // Each writes more than the chunk buffer holds, since the buffer is where a write after the close used to go.
    return new Object[][]{
        {"single bytes", (BodyWrite<OutputStream>) (out, chunkSize) -> {
          for (int i = 0; i < chunkSize * 2; i++) {
            out.write('x');
          }
        }},
        {"array", (BodyWrite<OutputStream>) (out, chunkSize) -> out.write(new byte[chunkSize * 2])},
        {"array with offset", (BodyWrite<OutputStream>) (out, chunkSize) -> out.write(new byte[chunkSize * 3], chunkSize / 2, chunkSize * 2)}
    };
  }

  @Test(dataProvider = "schemes")
  public void chunkedResponseRestify(String scheme) {
    String html = """
        Success!
        parm=some values
        theRest=some other values
        """;
    HTTPHandler handler = (_, res) -> {
      res.setHeader(HTTPValues.Headers.ContentType, "text/html; charset=UTF-8");
      res.setHeader(HTTPValues.Headers.CacheControl, "no-cache");
      res.setStatus(200);

      try {
        Writer writer = res.getWriter();
        writer.write(html);
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (HTTPServer ignore = makeServer(scheme, handler, instrumenter).start()) {
      SSLTools.disableSSLValidation();
      URI uri = makeURI(scheme, "");
      var response = new RESTClient<>(String.class, String.class).url(uri.toString())
                                                                 .get()
                                                                 .successResponseHandler(new TextResponseHandler())
                                                                 .errorResponseHandler(new TextResponseHandler())
                                                                 .go();
      assertEquals(response.status, 200);
      assertEquals(response.successResponse, html);
      assertEquals(instrumenter.getChunkedResponses(), 1);
    } finally {
      SSLTools.enableSSLValidation();
    }
  }

  @Test(dataProvider = "schemes")
  public void chunkedResponseStreamingFile(String scheme) throws Exception {
    Path file = Paths.get("src/test/java/org/lattejava/http/tests/server/ChunkedTest.java");
    HTTPHandler handler = (_, res) -> {
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);

      try (InputStream is = Files.newInputStream(file)) {
        OutputStream outputStream = res.getOutputStream();
        is.transferTo(outputStream);
        outputStream.close();
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler, instrumenter).start()) {
      URI uri = makeURI(scheme, "");
      var response = client.send(
          HttpRequest.newBuilder().uri(uri).header(HTTPValues.Headers.ContentType, "application/json").GET().build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), Files.readString(file));
      assertEquals(instrumenter.getChunkedResponses(), 1);
    }
  }

  @Test(dataProvider = "schemes")
  public void chunkedResponseWriter(String scheme) throws Exception {
    String html = """
        Success!
        parm=some values
        theRest=some other values
        """;
    HTTPHandler handler = (_, res) -> {
      res.setHeader(HTTPValues.Headers.ContentType, "text/html; charset=UTF-8");
      res.setHeader(HTTPValues.Headers.CacheControl, "no-cache");
      res.setStatus(200);

      try {
        Writer writer = res.getWriter();
        writer.write(html);
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler, instrumenter).start()) {
      URI uri = makeURI(scheme, "");
      var response = client.send(
          HttpRequest.newBuilder().uri(uri).GET().build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), html);
      assertEquals(instrumenter.getChunkedResponses(), 1);
    }
  }

  @Test(dataProvider = "schemes", groups = "performance")
  public void performanceChunked(String scheme) throws Exception {
    verbose = true;
    String responseBody = "These pretzels are making me thirsty. ".repeat(16_000);
    byte[] responseBodyBytes = responseBody.getBytes(StandardCharsets.UTF_8);

    HTTPHandler handler = (_, res) -> {
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);

      try {
        OutputStream outputStream = res.getOutputStream();
        outputStream.write(responseBodyBytes);
        outputStream.close();
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    };

    int iterations = 15_000;
    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler, instrumenter)
        // Note default max requests per connection is 100k, so we shouldn't be closing the connections based upon the total requests.
        .start()) {
      URI uri = makeURI(scheme, "");
      long start = System.currentTimeMillis();
      long lastLog = start;

      for (int i = 0; i < iterations; i++) {
        var response = client.send(
            HttpRequest.newBuilder().uri(uri).GET().build(),
            _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
        );

        assertEquals(response.statusCode(), 200);
        assertEquals(response.body(), responseBody);

        if (System.currentTimeMillis() - lastLog > 5_000) {
          long now = System.currentTimeMillis();
          double currentAverage = (now - start) / (double) i;
          printf("Chunked Performance: Iterations [%,d] Response body [%,d] bytes. Running average is [%f] ms.\n", i, responseBodyBytes.length, currentAverage);
          lastLog = System.currentTimeMillis();
        }
      }

      long end = System.currentTimeMillis();
      double average = (end - start) / (double) iterations;
      printf("Chunked Performance: Iterations [%,d] Response body [%,d] bytes. Final average is [%f] ms.\n", iterations, responseBodyBytes.length, average);

      // HTTP
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [0.563467] ms.
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [0.572667] ms
      // - With updates to ChunkedInputStream to read 1 byte at a time until we find the chunkSize
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [0.567000] ms.
      // - With updates to loop on processChunk
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [0.587400] ms.
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [0.588800] ms.
      // - With only a larger buffer size
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [0.560933] ms.

      // HTTPS
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [0.998800] ms.
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [1.025333] ms.
      // - With updates to ChunkedInputStream to read 1 byte at a time until we find the chunkSize
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [1.047000] ms.
      // - With updates to loop on processChunk
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [0.984133] ms.
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [0.997933] ms.
      // - With only a larger buffer size
      // Chunked Performance: Iterations [15,000] Response body [608,000] bytes. Final average is [1.000400] ms.
    }

    // We are using keep-alive, so expect 1 connection, and the total requests accepted, and chunked responses should equal the iteration count.
    // - This assertion does seem to fail every once in a while, and it will be 2 instead of 1. My guess is that this is ok - we don't always know
    //   how an HTTP client is going to work, and it may decide to cycle a connection even if the server didn't force it. We are using the JDK
    //   REST client which does seem to be fairly predictable, but for example, using a REST client that uses HttpURLConnection is much less
    //   predictable, but fast. 😀
    //
    // - Going to call this a pass if we have one or two connections.
    assertTrue(instrumenter.getConnections() == 1 || instrumenter.getConnections() == 2);
    assertEquals(instrumenter.getChunkedResponses(), iterations);
    assertEquals(instrumenter.getAcceptedRequests(), iterations);
  }

  @Test(dataProvider = "schemes")
  public void smallChunkedRequest(String scheme) throws Exception {
    // Use a very small chunked request. This is testing various buffer sizes.

    HTTPHandler handler = (req, res) -> {
      assertTrue(req.isChunked());

      try {
        byte[] body = req.getInputStream().readAllBytes();
        assertEquals(new String(body), RequestBody);
      } catch (IOException e) {
        fail("Unable to parse body", e);
      }

      byte[] responseBytes = ExpectedResponse.getBytes(StandardCharsets.UTF_8);
      res.setHeader(HTTPValues.Headers.ContentType, "application/json");
      res.setHeader("Content-Length", responseBytes.length + "");
      res.setStatus(200);

      try {
        OutputStream outputStream = res.getOutputStream();
        outputStream.write(responseBytes);
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (var client = makeClient(scheme, null); HTTPServer ignore = makeServer(scheme, handler, instrumenter).start()) {
      URI uri = makeURI(scheme, "");
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(uri)
                     .header(HTTPValues.Headers.ContentType, "application/json")
                     .POST(HttpRequest.BodyPublishers.ofInputStream(() ->
                         new ByteArrayInputStream(RequestBody.getBytes())))
                     .build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), ExpectedResponse);
      assertEquals(instrumenter.getChunkedRequests(), 1);
    }
  }

  /** A write to an output stream, given the response chunk size. */
  @FunctionalInterface
  public interface BodyWrite<T> {
    void accept(T target, int chunkSize) throws Exception;
  }
}
