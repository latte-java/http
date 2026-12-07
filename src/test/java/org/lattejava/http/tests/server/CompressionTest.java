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

  @Test(dataProvider = "schemes")
  public void notAcceptableEncodingSkipped(String scheme) throws Exception {
    // Use case: An encoding the client marks with a zero q-value is never applied; the server falls back to the next
    // acceptable encoding, or to no compression when none remain.
    HTTPHandler handler = (_, res) -> {
      res.setCompress(true);
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);
      try (InputStream is = Files.newInputStream(file)) {
        OutputStream outputStream = res.getOutputStream();
        is.transferTo(outputStream);
        outputStream.close();
      }
    };

    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler).start()) {
      URI uri = makeURI(scheme, "");

      // The only listed encoding is not acceptable, so the body is sent uncompressed.
      var response = client.send(
          HttpRequest.newBuilder().header(HTTPValues.Headers.AcceptEncoding, "gzip;q=0").uri(uri).GET().build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );
      assertEquals(response.statusCode(), 200);
      assertNull(response.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null));
      assertEquals(response.body(), Files.readString(file));

      // The first listed encoding is not acceptable, so the next one is used.
      var compressed = client.send(
          HttpRequest.newBuilder().header(HTTPValues.Headers.AcceptEncoding, "gzip;q=0, deflate").uri(uri).GET().build(),
          _ -> HttpResponse.BodySubscribers.ofByteArray()
      );
      assertEquals(compressed.statusCode(), 200);
      assertEquals(compressed.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null), HTTPValues.ContentEncodings.Deflate);
      assertEquals(new String(new InflaterInputStream(new ByteArrayInputStream(compressed.body())).readAllBytes(), StandardCharsets.UTF_8), Files.readString(file));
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

  @Test
  public void repeatedContentEncodingLinesDecodeEachEncoding() throws Exception {
    // Use case: A body encoded twice and labeled with one Content-Encoding line per encoding is decoded twice, the same
    // as when both encodings are listed on one line.
    var received = new AtomicReference<String>();
    HTTPHandler handler = (req, res) -> {
      received.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
      res.setStatus(200);
    };

    byte[] body = gzip(deflate("Hello world!".getBytes(StandardCharsets.UTF_8)));
    try (var ignore = makeServer("http", handler).start(); var socket = makeClientSocket("http")) {
      socket.setSoTimeout(10_000);
      var out = socket.getOutputStream();
      out.write(("POST / HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\nContent-Encoding: deflate\r\nContent-Encoding: gzip\r\nContent-Length: " + body.length + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
      out.write(body);
      out.flush();

      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertTrue(response.startsWith("HTTP/1.1 200 "), response);
      assertEquals(received.get(), "Hello world!");
    }
  }

  @Test(dataProvider = "schemes")
  public void xGzipAcceptEncoding(String scheme) throws Exception {
    // Use case: A client that only accepts the x-gzip alias gets a gzip-compressed response.
    HTTPHandler handler = (_, res) -> {
      res.setCompress(true);
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);
      try (InputStream is = Files.newInputStream(file)) {
        OutputStream outputStream = res.getOutputStream();
        is.transferTo(outputStream);
        outputStream.close();
      }
    };

    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler).start()) {
      var response = client.send(
          HttpRequest.newBuilder().header(HTTPValues.Headers.AcceptEncoding, "x-gzip").uri(makeURI(scheme, "")).GET().build(),
          _ -> HttpResponse.BodySubscribers.ofByteArray()
      );
      assertEquals(response.statusCode(), 200);
      assertEquals(response.headers().firstValue(HTTPValues.Headers.ContentEncoding).orElse(null), HTTPValues.ContentEncodings.Gzip);
      assertEquals(new String(new GZIPInputStream(new ByteArrayInputStream(response.body())).readAllBytes(), StandardCharsets.UTF_8), Files.readString(file));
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

  @Test(dataProvider = "schemes")
  public void unsupportedContentType(String scheme) throws Exception {
    // Use case: Tell the server we encoded the request using 'br'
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
      assertEquals(response.body(), "");
    }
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
}
