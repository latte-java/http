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

import static org.testng.Assert.*;

/**
 * Tests the HTTP server handles compression properly.
 *
 * @author Brian Pontarelli
 */
public class CompressionTest extends BaseTest {
  private static final String KeepAliveOK = """
      HTTP/1.1 200 \r
      connection: keep-alive\r
      content-length: 0\r
      \r
      """;

  private static final byte[] SmuggledRequestPrefix = "DELETE /badstuff HTTP/1.1\r\nX-Junk: ".getBytes(StandardCharsets.UTF_8);

  private static final List<String> SmugglingExpectedRequests = List.of(
      "POST /api/status Authorization [null] Body [a=1]",
      "GET /some/url Authorization [somesecret] Body []"
  );

  private static final List<String> SmugglingExpectedRequestsUnreadBody = List.of(
      "POST /api/status Authorization [null] Body []",
      "GET /some/url Authorization [somesecret] Body []"
  );

  private static final byte[] SmugglingVictimRequest = """
      GET /some/url HTTP/1.1\r
      Host: localhost:4242\r
      Authorization: somesecret\r
      \r
      """.getBytes(StandardCharsets.UTF_8);

  private final Path file = Paths.get("src/test/java/org/lattejava/http/tests/server/ChunkedTest.java");

  @DataProvider(name = "chunkedSchemes")
  public Object[][] chunkedSchemes() {
    return new Object[][]{
        {"http", true},
        {"http", false},
        {"https", true},
        {"https", false}
    };
  }

  @Test(dataProvider = "acceptEncodings")
  public void acceptEncoding_wildcardAndNotAcceptable(String acceptEncoding, Boolean compress, String expectedContentEncoding) throws Exception {
    // Use case: the response coding follows the Accept-Encoding wildcard, the codings the client marked as not acceptable,
    // and the handler's own compression setting, which wins when it turns compression off.
    HTTPHandler handler = (_, res) -> {
      // A null setting leaves compression at the server default, which is off for this test
      if (compress != null) {
        res.setCompress(compress);
      }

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

    try (var client = makeClient("http", null); var ignore = makeServer("http", handler).withCompressByDefault(false).start()) {
      var response = client.send(
          HttpRequest.newBuilder().uri(makeURI("http", "")).header(HTTPValues.Headers.AcceptEncoding, acceptEncoding).GET().build(),
          HttpResponse.BodyHandlers.ofByteArray()
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(response.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null), expectedContentEncoding);

      byte[] body = response.body();
      if ("gzip".equals(expectedContentEncoding)) {
        body = new GZIPInputStream(new ByteArrayInputStream(body)).readAllBytes();
      } else if ("deflate".equals(expectedContentEncoding)) {
        body = new InflaterInputStream(new ByteArrayInputStream(body)).readAllBytes();
      }

      assertEquals(new String(body, StandardCharsets.UTF_8), Files.readString(file));
    }
  }

  @Test
  public void acceptEncoding_nothingAcceptable() throws Exception {
    // Use case: the client rules out a body with no content coding and accepts no coding the server can write.
    //     Result: the body is sent with no content coding.
    //
    // This is lenient on purpose so that the handler's response still reaches the client. A strict server would answer
    // 406 Not Acceptable here (RFC 9110 sections 12.5.3 and 15.5.7). If we decide to be strict, this test is the one to change.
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

    try (var client = makeClient("http", null); var ignore = makeServer("http", handler).start()) {
      for (String acceptEncoding : List.of("*;q=0", "br, identity;q=0", "gzip;q=0, deflate;q=0, identity;q=0")) {
        var response = client.send(
            HttpRequest.newBuilder().uri(makeURI("http", "")).header(HTTPValues.Headers.AcceptEncoding, acceptEncoding).GET().build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8)
        );

        assertEquals(response.statusCode(), 200);
        assertNull(response.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null));
        assertEquals(response.body(), Files.readString(file));
      }
    }
  }

  @Test
  public void acceptEncoding_identityNotAcceptable_handlerEncodedBody() throws Exception {
    // Use case: the client rules out a body with no content coding, and the handler writes a body it has already encoded
    // and sets its Content-Encoding. The body and its Content-Encoding reach the client as the handler wrote them.
    byte[] encoded = "pretend this is brotli".getBytes(StandardCharsets.UTF_8);
    HTTPHandler handler = (_, res) -> {
      res.setHeader(HTTPValues.Headers.ContentEncoding, "br");
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);
      res.getOutputStream().write(encoded);
    };

    try (var client = makeClient("http", null); var ignore = makeServer("http", handler).withCompressByDefault(false).start()) {
      var response = client.send(
          HttpRequest.newBuilder().uri(makeURI("http", "")).header(HTTPValues.Headers.AcceptEncoding, "br, gzip, identity;q=0").GET().build(),
          HttpResponse.BodyHandlers.ofByteArray()
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(response.headers().allValues(HTTPValues.Headers.ContentEncoding), List.of("br"));
      assertEquals(response.body(), encoded);
    }
  }

  @DataProvider
  public Object[][] handlerEncodedBodyCompressSettings() {
    // setCompress, or null to leave the server default of on
    return new Object[][]{
        {null},
        {true}
    };
  }

  @Test(dataProvider = "handlerEncodedBodyCompressSettings")
  public void compress_handlerEncodedBody(Boolean compress) throws Exception {
    // Use case: compression is on, by default or by the handler, and the handler writes a body it has already encoded
    // and sets its Content-Encoding. The body isn't compressed again: it and its headers reach the client as written.
    byte[] encoded = "pretend this is brotli".getBytes(StandardCharsets.UTF_8);
    var willCompress = new AtomicReference<Boolean>();
    HTTPHandler handler = (_, res) -> {
      res.setHeader(HTTPValues.Headers.ContentEncoding, "br");
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setContentLength(encoded.length);
      res.setStatus(200);
      if (compress != null) {
        res.setCompress(compress);
      }

      willCompress.set(res.willCompress());
      res.getOutputStream().write(encoded);
    };

    try (var client = makeClient("http", null); var ignore = makeServer("http", handler).withCompressByDefault(true).start()) {
      var response = client.send(
          HttpRequest.newBuilder().uri(makeURI("http", "")).header(HTTPValues.Headers.AcceptEncoding, "br, gzip, deflate").GET().build(),
          HttpResponse.BodyHandlers.ofByteArray()
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(response.headers().allValues(HTTPValues.Headers.ContentEncoding), List.of("br"));
      assertEquals(response.headers().allValues(HTTPValues.Headers.ContentLength), List.of(String.valueOf(encoded.length)));
      assertEquals(response.headers().allValues(HTTPValues.Headers.Vary), List.of());
      assertEquals(response.body(), encoded);
      assertEquals(willCompress.get(), Boolean.FALSE);
    }
  }

  @DataProvider
  public Object[][] serverCompressedResponses() {
    // Compress by default, Accept-Encoding
    return new Object[][]{
        {true, "gzip"},
        {false, "gzip, identity;q=0"}
    };
  }

  @Test(dataProvider = "serverCompressedResponses")
  public void compress_willCompressAfterWrite(boolean compressByDefault, String acceptEncoding) throws Exception {
    // Use case: the server compresses the body, because compression is on or because the client rules out a body with
    // no content coding. The handler is told the body will be compressed both before and after it starts writing.
    var before = new AtomicReference<Boolean>();
    var after = new AtomicReference<Boolean>();
    HTTPHandler handler = (_, res) -> {
      res.setStatus(200);
      before.set(res.willCompress());
      res.getOutputStream().write("Hello world".getBytes(StandardCharsets.UTF_8));
      after.set(res.willCompress());
    };

    try (var client = makeClient("http", null); var ignore = makeServer("http", handler).withCompressByDefault(compressByDefault).start()) {
      var response = client.send(
          HttpRequest.newBuilder().uri(makeURI("http", "")).header(HTTPValues.Headers.AcceptEncoding, acceptEncoding).GET().build(),
          HttpResponse.BodyHandlers.ofByteArray()
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(response.headers().allValues(HTTPValues.Headers.ContentEncoding), List.of(HTTPValues.ContentEncodings.Gzip));
      assertEquals(before.get(), Boolean.TRUE);
      assertEquals(after.get(), Boolean.TRUE);
    }
  }

  @Test
  public void acceptEncoding_identityNotAcceptable_resetClearsHandlerSetting() throws Exception {
    // Use case: the handler turns compression off and then resets the response, which discards that setting, so a client
    // that rules out a body with no content coding gets the new response compressed.
    String body = "Hello world! ".repeat(500);
    HTTPHandler handler = (_, res) -> {
      res.setCompress(false);
      res.reset();
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);
      res.getOutputStream().write(body.getBytes(StandardCharsets.UTF_8));
    };

    try (var client = makeClient("http", null); var ignore = makeServer("http", handler).withCompressByDefault(false).start()) {
      var response = client.send(
          HttpRequest.newBuilder().uri(makeURI("http", "")).header(HTTPValues.Headers.AcceptEncoding, "gzip, identity;q=0").GET().build(),
          HttpResponse.BodyHandlers.ofByteArray()
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(response.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null), "gzip");
      assertEquals(new String(new GZIPInputStream(new ByteArrayInputStream(response.body())).readAllBytes(), StandardCharsets.UTF_8), body);
    }
  }

  @DataProvider(name = "acceptEncodings")
  public Object[][] acceptEncodings() {
    return new Object[][]{
        // Accept-Encoding, setCompress (null to leave the server default of off), expected Content-Encoding

        // The wildcard stands for the server's codings, and gzip is preferred
        {"*", true, "gzip"},
        {"*, gzip;q=0", true, "deflate"},
        {"br, *;q=0.5", true, "gzip"},

        // A coding that is not acceptable is not used
        {"gzip;q=0", true, null},
        {"gzip;q=0, deflate", true, "deflate"},
        {"gzip;q=0, deflate;q=0, *", true, null},

        // The client rules out a body with no coding, so compression being off by default doesn't apply
        {"gzip, identity;q=0", null, "gzip"},
        {"deflate, *;q=0", null, "deflate"},
        {"*, identity;q=0", null, "gzip"},

        // The handler turning compression off wins over a client that rules out a body with no coding
        {"gzip, identity;q=0", false, null},
        {"deflate, *;q=0", false, null},
        {"*, identity;q=0", false, null},

        // The x-gzip alias means gzip, whether the client accepts it or refuses it
        {"x-gzip", true, "gzip"},
        {"*, x-gzip;q=0", true, "deflate"},
        {"X-Gzip, identity;q=0", null, "gzip"},

        // Compression is off and a body with no coding is acceptable
        {"gzip", null, null},
        {"gzip", false, null},
        {"*", false, null}
    };
  }

  @Test(dataProvider = "schemes")
  public void contentEncoding_multipleHeaderLines(String scheme) throws Exception {
    // Use case: a request body encoded twice, with each coding on its own Content-Encoding header line, is decoded in the
    // reverse of the order applied and the handler reads the original bytes.
    String body = "Hello world! ".repeat(500);
    var headerLines = new AtomicReference<List<String>>();
    var contentEncodings = new AtomicReference<List<String>>();
    var received = new AtomicReference<String>();
    HTTPHandler handler = (req, res) -> {
      headerLines.set(List.copyOf(req.getHeaders(HTTPValues.Headers.ContentEncoding)));
      contentEncodings.set(List.copyOf(req.getContentEncodings()));
      received.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
      res.setStatus(200);
    };

    // Deflate first, then gzip
    byte[] encoded = gzip(deflate(body.getBytes(StandardCharsets.UTF_8)));

    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler).start()) {
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI(scheme, ""))
                     .header(HTTPValues.Headers.ContentEncoding, "deflate")
                     .header(HTTPValues.Headers.ContentEncoding, "gzip")
                     .POST(HttpRequest.BodyPublishers.ofByteArray(encoded))
                     .build(),
          HttpResponse.BodyHandlers.ofString()
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(headerLines.get(), List.of("deflate", "gzip"));
      assertEquals(contentEncodings.get(), List.of("deflate", "gzip"));
      assertEquals(received.get(), body);
    }
  }

  @Test(dataProvider = "compressedChunkedSchemes")
  public void compress(String scheme, String contentEncoding, String acceptEncoding) throws Exception {
    HTTPHandler handler = (req, res) -> {

      String body = new String(req.getInputStream().readAllBytes());
      assertEquals(body, "Hello world!");

      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);

      // Technically, this is ignored anytime compression is used, but we are testing if folks don't set it here
      res.setContentLength(Files.size(file));

      try (InputStream is = Files.newInputStream(file)) {
        OutputStream outputStream = res.getOutputStream();
        is.transferTo(outputStream);
        outputStream.close();
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    };

    String bodyString = "Hello world!";
    byte[] bodyBytes = bodyString.getBytes(StandardCharsets.UTF_8);
    var payload = bodyBytes;

    if (!contentEncoding.isEmpty()) {
      var requestEncodings = contentEncoding.toLowerCase().trim().split(",");
      for (String part : requestEncodings) {
        String encoding = part.trim();
        if (encoding.equals(HTTPValues.ContentEncodings.Deflate)) {
          payload = deflate(payload);
        } else if (encoding.equals(HTTPValues.ContentEncodings.Gzip) || encoding.equals(HTTPValues.ContentEncodings.XGzip)) {
          payload = gzip(payload);
        }
      }

      byte[] uncompressedBody = payload;

      // Sanity check on round trip compress/decompress
      for (int i = requestEncodings.length - 1; i >= 0; i--) {
        String encoding = requestEncodings[i].trim();
        if (encoding.equals(HTTPValues.ContentEncodings.Deflate)) {
          uncompressedBody = inflate(uncompressedBody);
        } else if (encoding.equals(HTTPValues.ContentEncodings.Gzip) || encoding.equals(HTTPValues.ContentEncodings.XGzip)) {
          uncompressedBody = ungzip(uncompressedBody);
        }
      }

      assertEquals(uncompressedBody, bodyBytes);
      assertEquals(new String(bodyBytes), bodyString);
    }

    var requestPayload = payload;

    // Make the request
    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler, instrumenter).start()) {
      URI uri = makeURI(scheme, "");
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(uri)
                     .header(HTTPValues.Headers.AcceptEncoding, acceptEncoding)
                     .header(HTTPValues.Headers.ContentEncoding, contentEncoding)
                     .header(HTTPValues.Headers.ContentType, "text/plain")
                     // In general, using a BodyPublishers.ofInputStream causes the client to use chunked transfer encoding.
                     // - Manually set the header because the body is small, and it may not chunk it otherwise.
                     .header(HTTPValues.Headers.TransferEncoding, "chunked")
                     .POST(HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(requestPayload)))
                     .build(),
          _ -> HttpResponse.BodySubscribers.ofInputStream()
      );

      assertEquals(response.statusCode(), 200);
      String expectedResponseEncoding = null;
      for (String part : acceptEncoding.toLowerCase().trim().split(",")) {
        expectedResponseEncoding = part.trim();
        break;
      }

      assertNotNull(expectedResponseEncoding);

      String result = null;
      InputStream responseInputStream = response.body();

      if (expectedResponseEncoding.isEmpty()) {
        result = new String(responseInputStream.readAllBytes());
      } else {
        assertEquals(response.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null), expectedResponseEncoding);
        if (expectedResponseEncoding.equals(HTTPValues.ContentEncodings.Deflate)) {
          result = new String(new InflaterInputStream(responseInputStream).readAllBytes());
        } else if (expectedResponseEncoding.equals(HTTPValues.ContentEncodings.Gzip) || expectedResponseEncoding.equals(HTTPValues.ContentEncodings.XGzip)) {
          result = new String(new GZIPInputStream(responseInputStream).readAllBytes(), StandardCharsets.UTF_8);
        }
      }

      assertEquals(result, Files.readString(file));
    }
  }

  @Test
  public void compressBadContentLength() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setCompress(true);
      res.setContentLength(1_000_000); // Ignored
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

    try (var client = makeClient("http", null); var ignore = makeServer("http", handler).withCompressByDefault(false).start()) {
      URI uri = makeURI("http", "");
      var response = client.send(HttpRequest.newBuilder()
                                            .header(HTTPValues.Headers.AcceptEncoding, HTTPValues.ContentEncodings.Gzip)
                                            .uri(uri)
                                            .GET()
                                            .build(),
          _ -> HttpResponse.BodySubscribers.ofInputStream());
      assertEquals(response.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null), HTTPValues.ContentEncodings.Gzip);
      assertEquals(response.statusCode(), 200);
      assertEquals(new String(new GZIPInputStream(response.body()).readAllBytes(), StandardCharsets.UTF_8), Files.readString(file));
    }
  }

  @Test(groups = "performance")
  public void compressPerformance() throws Exception {
    HTTPHandler handler = (_, res) -> {
      // Use case, do not call response.setCompress(true)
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

    for (boolean compress : List.of(true, false)) {
      CountingInstrumenter instrumenter = new CountingInstrumenter();
      try (var client = makeClient("http", null); var ignore = makeServer("http", handler, instrumenter).withCompressByDefault(compress).start()) {
        URI uri = makeURI("http", "");
        int counter = 25_000;
        long start = System.currentTimeMillis();
        for (int i = 0; i < counter; i++) {
          var response = compress
              ? client.send(HttpRequest.newBuilder().header(HTTPValues.Headers.AcceptEncoding, HTTPValues.ContentEncodings.Gzip).uri(uri).GET().build(), _ -> HttpResponse.BodySubscribers.ofInputStream())
              : client.send(HttpRequest.newBuilder().header(HTTPValues.Headers.AcceptEncoding, HTTPValues.ContentEncodings.Gzip).uri(uri).GET().build(), _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8));

          var result = compress
              ? new String(new GZIPInputStream((InputStream) response.body()).readAllBytes(), StandardCharsets.UTF_8)
              : response.body();

          assertEquals(response.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null), compress ? HTTPValues.ContentEncodings.Gzip : null);
          assertEquals(response.statusCode(), 200);
          assertEquals(result, Files.readString(file));
        }

        // With small requests like this, we expect compression to be a bit slower.
        //
        // [compression: true ][25,000] requests. Total time [7,677] ms, Avg [0.30708] ms
        // [compression: false][25,000] requests. Total time [3,298] ms, Avg [0.13192] ms

        long end = System.currentTimeMillis();
        long total = end - start;
        @SuppressWarnings("BigDecimalMethodWithoutRoundingCalled")
        BigDecimal avg = new BigDecimal(total).divide(new BigDecimal(counter));
        DecimalFormat formatter = new DecimalFormat("#,###");
        @SuppressWarnings("ConstantConditions")
        String mode = compress ? compress + " " : compress + "";
        println("[compression: " + mode + "][" + formatter.format(counter) + "] requests. Total time [" + (formatter.format(total)) + "] ms, Avg [" + avg + "] ms");
      }
    }
  }

  @Test(dataProvider = "smugglingContentEncodings")
  public void compressReadAfterClose(String contentEncoding) throws Exception {
    // Use case: A handler that closes a compressed body without reading it and then reads from it gets the end of the
    // body, not a decompression error.
    AtomicInteger read = new AtomicInteger(Integer.MIN_VALUE);
    HTTPHandler handler = (req, res) -> {
      InputStream is = req.getInputStream();
      is.close();
      read.set(is.read(new byte[16]));
      res.setStatus(200);
    };

    byte[] compressed = compressUsingContentEncoding("a=1".getBytes(StandardCharsets.UTF_8), contentEncoding);
    try (var client = makeClient("http", null); var ignore = makeServer("http", handler).start()) {
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI("http", ""))
                     .header(HTTPValues.Headers.ContentEncoding, contentEncoding)
                     .POST(HttpRequest.BodyPublishers.ofByteArray(compressed))
                     .build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(read.get(), -1);
    }
  }

  @Test(dataProvider = "smugglingContentEncodings")
  public void compressRequestSmuggling(String contentEncoding) throws Exception {
    // Use case: Bytes that follow the compressed data inside the Content-Length are discarded, so an unfinished request
    // hidden there is not completed by the next request on the connection.
    List<String> requests = Collections.synchronizedList(new ArrayList<>());
    byte[] compressed = compressUsingContentEncoding("a=1".getBytes(StandardCharsets.UTF_8), contentEncoding);

    // These bytes are not a gzip header, so the gzip decompressor stops instead of waiting for another member.
    byte[] padding = "AA".getBytes(StandardCharsets.UTF_8);
    int contentLength = compressed.length + padding.length + SmuggledRequestPrefix.length;

    try (var ignore = makeSmugglingServer("http", requests, true).start(); Socket socket = makeClientSocket("http")) {
      socket.setSoTimeout(5_000);
      OutputStream os = socket.getOutputStream();

      // Send only the compressed bytes and wait for the response, so the decompressor cannot buffer the smuggled bytes.
      os.write(makeSmugglingPreamble(contentEncoding, "Content-Length: " + contentLength));
      os.write(compressed);
      os.write(padding);
      os.flush();
      assertResponses(socket, 1);

      // Send the smuggled bytes followed by the next request.
      os.write(SmuggledRequestPrefix);
      os.write(SmugglingVictimRequest);
      os.flush();
      assertResponses(socket, 1);

      // Only the two real requests reached the handler.
      assertEquals(new ArrayList<>(requests), SmugglingExpectedRequests);
    }
  }

  @Test(dataProvider = "smugglingContentEncodingsAndReadBody")
  public void compressRequestSmugglingChunked(String contentEncoding, boolean readBody) throws Exception {
    // Use case: Chunks that follow the compressed data are consumed through the final chunk, so the next request on the
    // connection is handled whether or not the handler read the body.
    List<String> requests = Collections.synchronizedList(new ArrayList<>());

    // More trailing bytes than the decompressor buffers, so some are unread when it reports the end of the body.
    byte[] trailing = new byte[1024];
    Arrays.fill(trailing, (byte) 'A');

    ByteArrayOutputStream body = new ByteArrayOutputStream();
    body.write(compressUsingContentEncoding("a=1".getBytes(StandardCharsets.UTF_8), contentEncoding));
    body.write(trailing);

    try (var ignore = makeSmugglingServer("http", requests, readBody).start(); Socket socket = makeClientSocket("http")) {
      socket.setSoTimeout(5_000);
      OutputStream os = socket.getOutputStream();

      // Send the chunked request and the next request in one write.
      os.write(makeSmugglingPreamble(contentEncoding, "Transfer-Encoding: chunked"));
      os.write(chunkEncode(body.toByteArray(), 256, null));
      os.write(SmugglingVictimRequest);
      os.flush();

      // Both requests are answered and reached the handler.
      assertResponses(socket, 2);
      assertEquals(new ArrayList<>(requests), readBody ? SmugglingExpectedRequests : SmugglingExpectedRequestsUnreadBody);
    }
  }

  @Test(dataProvider = "smugglingAttacks")
  public void compressRequestSmugglingPadded(String scheme, String contentEncoding, boolean readBody) throws Exception {
    // Use case: An attack sent in one write, padded so the decompressor stops exactly at the smuggled bytes, has those
    // bytes discarded whether or not the handler reads the body.
    List<String> requests = Collections.synchronizedList(new ArrayList<>());
    byte[] compressed = compressUsingContentEncoding("a=1".getBytes(StandardCharsets.UTF_8), contentEncoding);

    // Pad with exactly as many bytes as the decompressor reads past the compressed data.
    byte[] padding = new byte[measureReadAhead(compressed, contentEncoding)];
    Arrays.fill(padding, (byte) 'A');
    int contentLength = compressed.length + padding.length + SmuggledRequestPrefix.length;

    try (var ignore = makeSmugglingServer(scheme, requests, readBody).start(); Socket socket = makeClientSocket(scheme)) {
      socket.setSoTimeout(5_000);
      OutputStream os = socket.getOutputStream();

      // Send the request, the smuggled bytes and the next request in one write.
      ByteArrayOutputStream attack = new ByteArrayOutputStream();
      attack.write(makeSmugglingPreamble(contentEncoding, "Content-Length: " + contentLength));
      attack.write(compressed);
      attack.write(padding);
      attack.write(SmuggledRequestPrefix);
      attack.write(SmugglingVictimRequest);
      os.write(attack.toByteArray());
      os.flush();

      // Only the two real requests are answered and reached the handler.
      assertResponses(socket, 2);
      assertEquals(new ArrayList<>(requests), readBody ? SmugglingExpectedRequests : SmugglingExpectedRequestsUnreadBody);
    }
  }

  @Test(dataProvider = "smugglingContentEncodings")
  public void compressUnreadCorruptBody(String contentEncoding) throws Exception {
    // Use case: A body that is not valid compressed data and is never read is discarded by its framing, so the next
    // request on the connection is still handled.
    List<String> requests = Collections.synchronizedList(new ArrayList<>());
    byte[] corrupt = "This is not compressed data.".getBytes(StandardCharsets.UTF_8);

    try (var ignore = makeSmugglingServer("http", requests, false).start(); Socket socket = makeClientSocket("http")) {
      socket.setSoTimeout(5_000);
      OutputStream os = socket.getOutputStream();

      // Send the corrupt body and the next request in one write.
      os.write(makeSmugglingPreamble(contentEncoding, "Content-Length: " + corrupt.length));
      os.write(corrupt);
      os.write(SmugglingVictimRequest);
      os.flush();

      // Both requests are answered and reached the handler.
      assertResponses(socket, 2);
      assertEquals(new ArrayList<>(requests), SmugglingExpectedRequestsUnreadBody);
    }
  }

  @Test(dataProvider = "schemes")
  public void compressedRequestBodyAtMaximumSize(String scheme) throws Exception {
    // Use case: A compressed request body that inflates to exactly the maximum request size reaches the handler intact.
    byte[] body = new byte[64 * 1024];
    var response = sendCompressedBody(scheme, HTTPValues.ContentEncodings.Gzip, gzip(body), 64 * 1024);
    assertEquals(response.statusCode(), 200);
    assertEquals(response.body(), body.length + "");
  }

  @Test(dataProvider = "schemes")
  public void compressedRequestBodyOverMaximumSize(String scheme) throws Exception {
    // Use case: A small compressed request body that inflates past the maximum request size is rejected with a 413.
    byte[] compressed = gzip(new byte[64 * 1024 + 1]);
    assertTrue(compressed.length < 64 * 1024);

    var response = sendCompressedBody(scheme, HTTPValues.ContentEncodings.Gzip, compressed, 64 * 1024);
    assertEquals(response.statusCode(), 413);
    assertEquals(response.body(), "");
  }

  @Test(dataProvider = "schemes")
  public void compressWithNothingWritten(String scheme) throws Exception {
    // Use case: A response with compression enabled that never writes a body carries no Content-Encoding.
    HTTPHandler handler = (_, res) -> {
      res.setCompress(true);
      res.setStatus(200);
    };

    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler).start()) {
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI(scheme, ""))
                     .header(HTTPValues.Headers.AcceptEncoding, HTTPValues.ContentEncodings.Gzip)
                     .GET()
                     .build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8));

      assertEquals(response.statusCode(), 200);
      assertNull(response.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null));
      assertEquals(response.headers().firstValue(HTTPValues.Headers.ContentLength).orElse(null), "0");
      assertEquals(response.body(), "");
    }
  }

  @Test(dataProvider = "schemes")
  public void compressWithContentLength(String scheme) throws Exception {
    // Use case: Compress the request w/out using chunked transfer encoding.
    // - The JDK rest client is hard to predict sometimes, but I think the body is small enough it won't chunk it up.
    String bodyString = "Hello world!";
    byte[] bodyBytes = bodyString.getBytes(StandardCharsets.UTF_8);
    var payload = gzip(bodyBytes);

    HTTPHandler handler = (req, res) -> {

      assertFalse(req.isChunked());

      // We forced a Content-Length by telling the JDK client not to chunk, so it will be present.
      // - We can still correctly use the Content-Length because it is used by the FixedLengthInputStream which
      //   is below the decompression. See HTTPInputStream.initialize
      var contentLength = req.getHeader(HTTPValues.Headers.ContentLength);
      assertEquals(contentLength, payload.length + "");

      // Because we are compressed, the decompressed length differs from the compressed Content-Length
      byte[] readBytes = req.getInputStream().readAllBytes();
      assertEquals(readBytes.length, bodyBytes.length);
      assertNotEquals(readBytes.length, payload.length);

      String body = new String(readBytes);
      assertEquals(body, bodyString);

      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);
    };

    // This publisher should cause a fixed length request.
    var bodyPublisher = HttpRequest.BodyPublishers.ofByteArray(payload);

    try (var client = makeClient(scheme, null);
         var ignore = makeServer(scheme, handler, (Instrumenter) null).start()) {

      URI uri = makeURI(scheme, "");
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(uri)
                     .header(HTTPValues.Headers.ContentEncoding, "gzip")
                     .header(HTTPValues.Headers.ContentType, "text/plain")
                     .POST(bodyPublisher)
                     .build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), "");
    }
  }

  @DataProvider(name = "compressedChunkedSchemes")
  public Object[][] compressedChunkedSchemes() {
    Object[][] compressOptions = new Object[][]{
        // Content-Encoding, Accept-Encoding

        // No compression on request, or response
        {"", ""},

        // Only request
        {"deflate", ""},
        {"gzip", ""},

        // Only response
        {"", "deflate"},
        {"", "gzip"},

        // Same on request and response
        {"deflate", "deflate"},
        {"gzip", "gzip"},

        // UC, and mixed case, http
        {"Deflate", "Deflate"},
        {"Gzip", "Gzip"},

        // Multiple accept values, expect to use the first, http
        {"deflate", "deflate, gzip"},
        {"gzip", "gzip, deflate"},

        // Multiple request values, this means we will use multiple passes of compression, https
        {"deflate, gzip", "deflate, gzip"},
        {"gzip, deflate", "gzip, deflate"},

        // x-gzip with mixed case alias, https
        {"x-gzip", "deflate, gzip"},
        {"X-Gzip, deflate", "gzip, deflate"},
        {"deflate, x-gzip", "gzip, deflate"},
    };

    // For each scheme
    Object[][] schemes = schemes();
    Object[][] result = new Object[compressOptions.length * 2][3];

    int index = 0;
    for (Object[] compressOption : compressOptions) {
      for (Object[] scheme : schemes) {
        result[index][0] = scheme[0];         // scheme
        result[index][1] = compressOption[0]; // Content-Encoding
        result[index][2] = compressOption[1]; // Accept-Encoding
        index++;
      }
    }

    // scheme, Content-Encoding, Accept-Encoding
    return result;
  }

  @Test(dataProvider = "chunkedSchemes")
  public void requestedButNotAccepted(String scheme, boolean chunked) throws Exception {
    // Use case: setCompress(true), but the request does not contain the 'Accept-Encoding' header.
    //     Result: no compression
    HTTPHandler handler = (_, res) -> {
      res.setCompress(true);
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);

      // Technically, this is ignored anytime compression is used, but we are testing if folks don't set it here
      if (!chunked) {
        res.setContentLength(Files.size(file));
      }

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
          HttpRequest.newBuilder().uri(uri).GET().build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );

      assertNull(response.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null));
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), Files.readString(file));
    }
  }

  @DataProvider
  public Object[][] malformedCompressedBodies() {
    return new Object[][]{
        {"http", HTTPValues.ContentEncodings.Gzip},
        {"http", HTTPValues.ContentEncodings.Deflate},
        {"https", HTTPValues.ContentEncodings.Gzip},
        {"https", HTTPValues.ContentEncodings.Deflate},
    };
  }

  @Test(dataProvider = "malformedCompressedBodies")
  public void malformedCompressedRequestBody(String scheme, String contentEncoding) throws Exception {
    // Use case: A request body that isn't valid data for its declared Content-Encoding is rejected with 400, and the
    // handler sees a ContentDecodingException.
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, res) -> {
      try {
        req.getInputStream().readAllBytes();
      } catch (Throwable t) {
        thrown.set(t);
        throw t;
      }
      res.setStatus(200);
    };

    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler).start()) {
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI(scheme, ""))
                     .header(HTTPValues.Headers.ContentEncoding, contentEncoding)
                     .header(HTTPValues.Headers.ContentType, "application/octet-stream")
                     .POST(HttpRequest.BodyPublishers.ofByteArray("This is not compressed.".getBytes(StandardCharsets.UTF_8)))
                     .build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8));
      assertEquals(response.statusCode(), 400);
      assertTrue(thrown.get() instanceof ContentDecodingException, String.valueOf(thrown.get()));
      assertTrue(thrown.get().getCause() instanceof ZipException, String.valueOf(thrown.get().getCause()));
    }
  }

  @Test(dataProvider = "schemes")
  public void unsupportedContentEncodingSetByHandler(String scheme) throws Exception {
    // Use case: A handler that changes the Content-Encoding to a coding the server can't decode, after the request
    // passed validation, gets a ContentDecodingException when it reads the body instead of bytes that are still
    // encoded, and the request is answered with 400.
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, res) -> {
      req.setHeader(HTTPValues.Headers.ContentEncoding, "gzip, br");
      try {
        req.getInputStream().readAllBytes();
      } catch (Throwable t) {
        thrown.set(t);
        throw t;
      }
      res.setStatus(200);
    };

    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler).start()) {
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI(scheme, ""))
                     .header(HTTPValues.Headers.ContentEncoding, HTTPValues.ContentEncodings.Gzip)
                     .header(HTTPValues.Headers.ContentType, "application/octet-stream")
                     .POST(HttpRequest.BodyPublishers.ofByteArray(gzip("Hello World".getBytes(StandardCharsets.UTF_8))))
                     .build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8));
      assertEquals(response.statusCode(), 400);
      assertTrue(thrown.get() instanceof ContentDecodingException, String.valueOf(thrown.get()));
      assertEquals(thrown.get().getMessage(), "Unable to decode the request body. The server can't decode the Content-Encoding [br].");
    }
  }

  @Test(dataProvider = "contentEncoding")
  public void emptyChunkedCompressedRequestBody(String contentEncoding) throws Exception {
    // Use case: A chunked request with no body bytes has nothing to decode, whichever content encodings it names, so
    // the handler reads an empty body without an error and the keep-alive connection serves the next request. HTTP/2
    // does the same for a body with no content-length.
    List<Integer> bodyLengths = Collections.synchronizedList(new ArrayList<>());
    HTTPHandler handler = (req, res) -> {
      bodyLengths.add(req.getInputStream().readAllBytes().length);
      res.setStatus(200);
    };

    String requests = """
        POST / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        {contentEncoding}Transfer-Encoding: chunked\r
        \r
        0\r
        \r
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """.replace("{contentEncoding}", contentEncoding.isEmpty() ? "" : "Content-Encoding: " + contentEncoding + "\r\n");

    try (var ignore = makeServer("http", handler).withSendDateHeader(false).start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(5_000);

      // Send the request with the empty body and the next request in one write.
      socket.getOutputStream().write(requests.getBytes(StandardCharsets.UTF_8));

      // Both requests are answered.
      String expected = KeepAliveOK + KeepAliveOK;
      byte[] actual = socket.getInputStream().readNBytes(expected.getBytes(StandardCharsets.UTF_8).length);
      assertEquals(new String(actual, StandardCharsets.UTF_8), expected);
      assertEquals(new ArrayList<>(bodyLengths), List.of(0, 0));
    }
  }

  @DataProvider
  public Object[][] truncatedCompressedBodies() {
    return new Object[][]{
        {HTTPValues.ContentEncodings.Gzip, false},
        {HTTPValues.ContentEncodings.Gzip, true},
        {HTTPValues.ContentEncodings.Deflate, false},
        {HTTPValues.ContentEncodings.Deflate, true},
    };
  }

  @Test(dataProvider = "truncatedCompressedBodies")
  public void truncatedCompressedRequestBody(String contentEncoding, boolean chunked) throws Exception {
    // Use case: A request body that arrives whole but whose compressed data ends early is rejected with 400, and the
    // handler sees a ContentDecodingException.
    var thrown = new AtomicReference<Throwable>();
    HTTPHandler handler = (req, res) -> {
      try {
        req.getInputStream().readAllBytes();
      } catch (Throwable t) {
        thrown.set(t);
        throw t;
      }
      res.setStatus(200);
    };

    // Compress a body and cut off its end.
    byte[] body = "This body is compressed and then cut short. ".repeat(100).getBytes(StandardCharsets.UTF_8);
    byte[] compressed = contentEncoding.equals(HTTPValues.ContentEncodings.Gzip) ? gzip(body) : deflate(body);
    byte[] truncated = Arrays.copyOf(compressed, compressed.length - 12);
    var publisher = chunked
        ? HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream(truncated))
        : HttpRequest.BodyPublishers.ofByteArray(truncated);

    try (var client = makeClient("http", null); var ignore = makeServer("http", handler).start()) {
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI("http", ""))
                     .header(HTTPValues.Headers.ContentEncoding, contentEncoding)
                     .header(HTTPValues.Headers.ContentType, "application/octet-stream")
                     .POST(publisher)
                     .build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8));
      assertEquals(response.statusCode(), 400);
      assertTrue(thrown.get() instanceof ContentDecodingException, String.valueOf(thrown.get()));
      assertTrue(thrown.get().getCause() instanceof EOFException, String.valueOf(thrown.get().getCause()));
    }
  }

  @Test(dataProvider = "chunkedSchemes")
  public void requestedButNotAccepted_unSupportedEncoding(String scheme, boolean chunked) throws Exception {
    // Use case: setCompress(true), and 'Accept-Encoding: br' which is valid, but not yet supported
    //     Result: no compression
    HTTPHandler handler = (_, res) -> {
      res.setCompress(true);

      // Testing an indecisive user, can't make up their mind... this is allowed as long as you have not written ay bytes.
      res.setCompress(true);
      res.setCompress(false);
      res.setCompress(true);
      res.setCompress(false);
      res.setCompress(true);

      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);

      // Technically, this is ignored anytime compression is used, but we are testing if folks don't set it here
      if (!chunked) {
        res.setContentLength(Files.size(file));
      }

      try (InputStream is = Files.newInputStream(file)) {
        OutputStream outputStream = res.getOutputStream();
        is.transferTo(outputStream);

        // Try to call setCompress, expect an exception - we cannot change modes once we've written to the OutputStream.
        try {
          res.setCompress(false);
          fail("Expected setCompress(false) to fail hard!");
        } catch (IllegalStateException expected) {
        }

        outputStream.close();
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler, instrumenter).start()) {
      URI uri = makeURI(scheme, "");
      var response = client.send(
          HttpRequest.newBuilder().header(HTTPValues.Headers.AcceptEncoding, "br").uri(uri).GET().build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );

      assertNull(response.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null));
      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), Files.readString(file));
    }
  }

  @DataProvider(name = "smugglingAttacks")
  public Object[][] smugglingAttacks() {
    return Arrays.stream(smugglingContentEncodingsAndReadBody())
                 .flatMap(row -> Stream.of(new Object[]{"http", row[0], row[1]}, new Object[]{"https", row[0], row[1]}))
                 .toArray(Object[][]::new);
  }

  @DataProvider(name = "smugglingContentEncodings")
  public Object[][] smugglingContentEncodings() {
    return new Object[][]{
        {HTTPValues.ContentEncodings.Gzip},
        {HTTPValues.ContentEncodings.Deflate},
        {HTTPValues.ContentEncodings.Gzip + ", " + HTTPValues.ContentEncodings.Deflate},
        {HTTPValues.ContentEncodings.Deflate + ", " + HTTPValues.ContentEncodings.Gzip}
    };
  }

  @DataProvider(name = "smugglingContentEncodingsAndReadBody")
  public Object[][] smugglingContentEncodingsAndReadBody() {
    return Arrays.stream(smugglingContentEncodings())
                 .flatMap(row -> Stream.of(new Object[]{row[0], true}, new Object[]{row[0], false}))
                 .toArray(Object[][]::new);
  }

  @Test(dataProvider = "schemes")
  public void unsupportedContentType(String scheme) throws Exception {
    // Use case: A request that names a content coding the server can't decode is answered with an empty 415 that
    // lists the codings the server decodes.
    HTTPHandler handler = (_, res) -> {
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);
    };

    // The body isn't actually encoded, that is ok, we will validate that 'br' is not supported when we validate the preamble.
    var bodyPublisher = HttpRequest.BodyPublishers.ofInputStream(() -> new ByteArrayInputStream("Hello World".getBytes(StandardCharsets.UTF_8)));

    try (var client = makeClient(scheme, null);
         var ignore = makeServer(scheme, handler, (Instrumenter) null).start()) {

      URI uri = makeURI(scheme, "");
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(uri)
                     .header(HTTPValues.Headers.ContentEncoding, "br")
                     .header(HTTPValues.Headers.ContentType, "text/plain")
                     .POST(bodyPublisher)
                     .build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );

      // Expect a 415 w/ an empty body response
      assertEquals(response.statusCode(), 415);
      assertEquals(response.headers().allValues(HTTPValues.Headers.AcceptEncoding), List.of("gzip, deflate"));
      assertEquals(response.body(), "");
    }
  }

  private void assertResponses(Socket socket, int count) throws IOException {
    String expected = KeepAliveOK.repeat(count);
    byte[] actual = socket.getInputStream().readNBytes(expected.getBytes(StandardCharsets.UTF_8).length);
    assertEquals(new String(actual, StandardCharsets.UTF_8), expected);
  }

  private byte[] makeSmugglingPreamble(String contentEncoding, String framingHeader) {
    return """
        POST /api/status HTTP/1.1\r
        Host: localhost:4242\r
        Content-Encoding: {contentEncoding}\r
        {framingHeader}\r
        \r
        """.replace("{contentEncoding}", contentEncoding)
           .replace("{framingHeader}", framingHeader)
           .getBytes(StandardCharsets.UTF_8);
  }

  private HTTPServer makeSmugglingServer(String scheme, List<String> requests, boolean readBody) {
    // The handler records each request it sees, and reads the body only when asked to.
    HTTPHandler handler = (req, res) -> {
      String body = readBody ? new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8) : "";
      requests.add(req.getMethod() + " " + req.getPath() + " Authorization [" + req.getHeader("Authorization") + "] Body [" + body + "]");
      res.setStatus(200);
    };

    return makeServer(scheme, handler).withSendDateHeader(false);
  }

  /**
   * Measures how many bytes past the compressed data the server's decompressors read from the body.
   *
   * @param compressed      The compressed bytes.
   * @param contentEncoding The Content-Encoding header value used to compress the bytes.
   * @return The number of bytes read past the end of the compressed data.
   */
  private int measureReadAhead(byte[] compressed, String contentEncoding) throws IOException {
    byte[] source = Arrays.copyOf(compressed, compressed.length + 2048);
    Arrays.fill(source, compressed.length, source.length, (byte) 'A');

    // Wrap in the same order as the server, the last encoding is the closest to the source.
    CountingInputStream counting = new CountingInputStream(new ByteArrayInputStream(source));
    InputStream stream = counting;
    String[] encodings = contentEncoding.split(",");
    for (int i = encodings.length - 1; i >= 0; i--) {
      String encoding = encodings[i].trim();
      stream = encoding.equals(HTTPValues.ContentEncodings.Deflate) ? new InflaterInputStream(stream) : new GZIPInputStream(stream);
    }

    assertEquals(new String(stream.readAllBytes(), StandardCharsets.UTF_8), "a=1");
    return counting.count - compressed.length;
  }

  private HttpResponse<String> sendCompressedBody(String scheme, String contentEncoding, byte[] payload,
                                                  long maxRequestBodySize) throws Exception {
    // The handler reports how many decompressed bytes it read.
    HTTPHandler handler = (req, res) -> {
      byte[] body = req.getInputStream().readAllBytes();
      res.setStatus(200);
      res.getOutputStream().write((body.length + "").getBytes(StandardCharsets.UTF_8));
    };

    try (var client = makeClient(scheme, null);
         var ignore = makeServer(scheme, handler).withMaxRequestBodySize(Map.of("*", maxRequestBodySize)).start()) {
      return client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI(scheme, ""))
                     .header(HTTPValues.Headers.ContentEncoding, contentEncoding)
                     .header(HTTPValues.Headers.ContentType, "application/octet-stream")
                     .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                     .build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8));
    }
  }

  /**
   * Counts the bytes read from the delegate. Like the server's body streams, it reports nothing as available.
   */
  private static class CountingInputStream extends InputStream {
    private final InputStream delegate;

    private int count;

    private CountingInputStream(InputStream delegate) {
      this.delegate = delegate;
    }

    @Override
    public int read() throws IOException {
      int b = delegate.read();
      if (b >= 0) {
        count++;
      }

      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int read = delegate.read(b, off, len);
      if (read > 0) {
        count += read;
      }

      return read;
    }
  }
}
