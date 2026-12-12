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
package org.lattejava.http.tests.util;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import com.inversoft.json.*;
import org.lattejava.http.ParseException;
import org.lattejava.http.io.PushbackInputStream;
import org.lattejava.http.tests.io.*;
import org.lattejava.http.tests.server.*;

import static org.testng.Assert.*;

/**
 * Tests the HTTPTools utility class.
 *
 * @author Brian Pontarelli
 */
@Test
public class HTTPToolsTest extends BaseTest {
  @Test
  public void getMaxRequestBodySize() {
    var configuration = Map.of(
        "*", 1L,
        "application/*", 2L,
        "application/json", 3L,
        "application/x-www-form-urlencoded", 4L,
        "multipart/form-data", 5L,
        "text/*", 6L,
        "text/html", 7L
    );

    assertMaxConfiguredSize(null, 1, configuration);
    assertMaxConfiguredSize("application/json", 3, configuration);
    assertMaxConfiguredSize("application/json-patch+json", 2, configuration);
    assertMaxConfiguredSize("application/octet-stream", 2, configuration);
    assertMaxConfiguredSize("application/pdf", 2, configuration);
    assertMaxConfiguredSize("application/x-www-form-urlencoded", 4, configuration);
    assertMaxConfiguredSize("multipart/form-data", 5, configuration);
    assertMaxConfiguredSize("text/css", 6, configuration);
    assertMaxConfiguredSize("text/html", 7, configuration);

    // Mixed case
    assertMaxConfiguredSize("Application/JSON", 3, configuration);

    // We don't expect this at runtime, but ideally we won't explode. These would be invalid values.
    // - Some of these are legit Content-Type headers, but at runtime we will have already parsed the header so we do
    //   not expect any attributes;
    assertMaxConfiguredSize("", 1, configuration);
    assertMaxConfiguredSize("null", 1, configuration);
    assertMaxConfiguredSize("application/json; foo=bar", 2, configuration);
    assertMaxConfiguredSize("multipart/form-data; boundary=------", 1, configuration);
    assertMaxConfiguredSize("text/css; charset=ISO-8859-1", 6, configuration);
    assertMaxConfiguredSize("text/unexpected", 6, configuration);
    assertMaxConfiguredSize("text/unexpected/value", 6, configuration);
  }

  @Test
  public void parseAcceptEncoding() {
    // Use case: the acceptable codings come back ordered by weight, in the order sent where the weights are equal, and
    // the codings with a weight of zero are collected separately in the order sent.
    List<String> notAcceptable = new ArrayList<>();
    assertEquals(HTTPTools.parseAcceptEncoding("gzip, deflate, br", notAcceptable), List.of("gzip", "deflate", "br"));
    assertEquals(notAcceptable, List.of());

    // Every valid form of the weight, from the lowest to the highest
    List<String> acceptable = HTTPTools.parseAcceptEncoding(
        "a;q=0.001, b;q=0.999, c;q=1.000, d;q=0.5, e;q=1., f;q=0., g;q=0.0, h;q=0.000, i;q=0, j;q=1, k;q=1.0, l;q=0.50, m",
        notAcceptable);
    assertEquals(acceptable, List.of("c", "e", "j", "k", "m", "b", "d", "l", "a"));
    assertEquals(notAcceptable, List.of("f", "g", "h", "i"));

    // Whitespace, empty list members, parameters other than the weight and an uppercase weight name
    notAcceptable.clear();
    acceptable = HTTPTools.parseAcceptEncoding(" gzip ;\tQ=0.5 ,, \t, deflate; level=9; q=0.8 ,br ; Q=0;x=y,zstd;level=3,", notAcceptable);
    assertEquals(acceptable, List.of("zstd", "deflate", "gzip"));
    assertEquals(notAcceptable, List.of("br"));

    // More codings than the parser first makes room for
    notAcceptable.clear();
    acceptable = HTTPTools.parseAcceptEncoding("a;q=0.1, b;q=0.2, c;q=0.3, d;q=0.4, e;q=0.5, f;q=0, g;q=0.6", notAcceptable);
    assertEquals(acceptable, List.of("g", "e", "d", "c", "b", "a"));
    assertEquals(notAcceptable, List.of("f"));

    // Nothing acceptable
    notAcceptable.clear();
    assertEquals(HTTPTools.parseAcceptEncoding("", notAcceptable), List.of());
    assertEquals(HTTPTools.parseAcceptEncoding(" , ", notAcceptable), List.of());
    assertEquals(notAcceptable, List.of());
    assertEquals(HTTPTools.parseAcceptEncoding("gzip;q=0, *;q=0", notAcceptable), List.of());
    assertEquals(notAcceptable, List.of("gzip", "*"));

    // The codings with a weight of zero are dropped when there is nowhere to collect them
    assertEquals(HTTPTools.parseAcceptEncoding("gzip;q=0, deflate", null), List.of("deflate"));
    assertEquals(HTTPTools.parseAcceptEncoding("gzip;Q=0, deflate;Q=0.5, br"), List.of("br", "deflate"));
  }

  @Test
  public void parseAcceptEncoding_conflictingDuplicates() {
    // Use case: a coding named more than once is acceptable when any of its entries has a weight above zero, whichever
    // order they come in and whatever their letter case. It is then not reported as not acceptable.
    List<String> notAcceptable = new ArrayList<>();
    assertEquals(HTTPTools.parseAcceptEncoding("gzip, gzip;q=0, br;q=0", notAcceptable), List.of("gzip"));
    assertEquals(notAcceptable, List.of("br"));

    notAcceptable.clear();
    assertEquals(HTTPTools.parseAcceptEncoding("identity;q=0, deflate, Identity;q=0.5", notAcceptable), List.of("deflate", "Identity"));
    assertEquals(notAcceptable, List.of());

    notAcceptable.clear();
    assertEquals(HTTPTools.parseAcceptEncoding("*;q=0, *", notAcceptable), List.of("*"));
    assertEquals(notAcceptable, List.of());

    // Codings already in the list the caller passed are left alone
    notAcceptable.add("gzip");
    assertEquals(HTTPTools.parseAcceptEncoding("gzip, br;q=0", notAcceptable), List.of("gzip"));
    assertEquals(notAcceptable, List.of("gzip", "br"));
  }

  @Test
  public void parseAcceptEncoding_invalidQValue() {
    // Use case: a q parameter that is not a qvalue as RFC 9110 section 12.4.2 defines it is ignored. The coding is
    // acceptable and keeps its place among the codings sent without a weight.
    List<String> invalid = List.of(
        // Not a number, or not finite
        "NaN", "Infinity", "-Infinity", "abc", "", " ",
        // Signed
        "-1", "-0", "-0.5", "+0.5", "+1",
        // Above one
        "5", "2", "1.5", "1.001",
        // More than three decimal places, or no leading digit
        "0.1234", "0.0000", "1.0000", ".5",
        // Forms that only a Java floating point parser accepts
        "1f", "0.5d", "0x1p-1", "1e-1", "5e-1"
    );

    for (String q : invalid) {
      List<String> notAcceptable = new ArrayList<>();
      List<String> acceptable = HTTPTools.parseAcceptEncoding("low;q=0.5, first, bad;q=" + q + ", last", notAcceptable);
      assertEquals(acceptable, List.of("first", "bad", "last", "low"), "q=[" + q + "]");
      assertEquals(notAcceptable, List.of(), "q=[" + q + "]");
    }
  }

  @Test
  public void parseAcceptEncoding_xGzip() {
    // Use case: the x-gzip alias is reported as gzip in any letter case, both when it is acceptable and when it is not.
    List<String> notAcceptable = new ArrayList<>();
    assertEquals(HTTPTools.parseAcceptEncoding("deflate;q=0.5, X-Gzip", notAcceptable), List.of("gzip", "deflate"));
    assertEquals(notAcceptable, List.of());

    assertEquals(HTTPTools.parseAcceptEncoding("deflate, x-GZIP;q=0", notAcceptable), List.of("deflate"));
    assertEquals(notAcceptable, List.of("gzip"));

    assertEquals(HTTPTools.parseAcceptEncoding("x-gzip"), List.of("gzip"));
  }

  @Test
  public void parseContentLength() {
    // Use case: Only values made entirely of ASCII digits that fit in a long are accepted as a Content-Length, and
    // leading zeros are allowed and don't change the value.
    assertEquals(HTTPTools.parseContentLength("0"), 0L);
    assertEquals(HTTPTools.parseContentLength("42"), 42L);
    assertEquals(HTTPTools.parseContentLength("007"), 7L);
    assertEquals(HTTPTools.parseContentLength("00"), 0L);
    assertEquals(HTTPTools.parseContentLength(String.valueOf(Long.MAX_VALUE)), Long.MAX_VALUE);

    for (String invalid : Arrays.asList(null, "", "+5", "-5", " 5", "5 ", "0x5", "\u0665", "9223372036854775808")) {
      expectThrows(NumberFormatException.class, () -> HTTPTools.parseContentLength(invalid));
    }
  }

  @Test
  public void parseEncodedData() {
    // Happy path
    assertEncodedData("bar", "bar", StandardCharsets.UTF_8);

    // Note, there are 3 try/catches in the parseEncodedDate. This tests them in order, each hitting a specific try/catch.

    // Bad name encoding
    assertEncodedData("bar&%%%=baz", "bar", StandardCharsets.UTF_8);

    // Bad value encoding
    assertEncodedData("bar&bar=ba%å&=boom", "bar", StandardCharsets.UTF_8);

    // Bad value encoding
    assertEncodedData("bar&bar=% % %", "bar", StandardCharsets.UTF_8);

    // UTF-8 encoding of characters not in the ISO-8859-1 character set
    assertEncodedData("😎", "😎", StandardCharsets.UTF_8);
    assertEncodedData("€", "€", StandardCharsets.UTF_8);

    // UTF-8 encoding of characters are that also in the ISO-8859-1 character set but have different mappings
    assertEncodedData("é", "é", StandardCharsets.UTF_8);
    assertEncodedData("Héllö", "Héllö", StandardCharsets.UTF_8);

    // These UTF-8 double byte values are outside ISO-8559-1, so we should expect them to not render correctly. See next test.
    assertHexValue("😎", "D83D DE0E");
    assertHexValue("€", "20AC");

    // ISO-8559-1 encoding of characters outside the ISO-8559-1 character set
    assertEncodedData("😎", "?", StandardCharsets.ISO_8859_1);
    assertEncodedData("€", "?", StandardCharsets.ISO_8859_1);

    // These values are within the ISO-8559-1 charset, expect them to render correctly.
    assertHexValue("é", "E9");
    assertHexValue("Héllö", "48 E9 6C 6C F6");

    // ISO-8559-1 encoding of non-ASCII characters inside the character set
    assertEncodedData("é", "é", StandardCharsets.ISO_8859_1);
    assertEncodedData("Héllö", "Héllö", StandardCharsets.ISO_8859_1);

    // Mixing and matching. Expect some wonky behavior.
    // - Encoded using ISO-8559-1 and decoded as UTF-8
    assertEncodedData("Héllö", "H�ll�", StandardCharsets.ISO_8859_1, StandardCharsets.UTF_8);
    assertEncodedData("Hello world", "Hello world", StandardCharsets.ISO_8859_1, StandardCharsets.UTF_8);
    // The é and the ö will fail to render because while this character exists in both character sets, they are encoded differently.
    // - So we should expect them to render incorrectly.
    // - See below, this is just here to validate why the above assertions are accurate.
    assertHexValue("Héllö", "48    E9 6C 6C F6   ", StandardCharsets.ISO_8859_1);
    assertHexValue("Héllö", "48 C3 A9 6C 6C C3 B6", StandardCharsets.UTF_8);

    // - Reverse order
    assertEncodedData("Héllö", "HÃ©llÃ¶", StandardCharsets.UTF_8, StandardCharsets.ISO_8859_1);
    assertEncodedData("Hello world", "Hello world", StandardCharsets.UTF_8, StandardCharsets.ISO_8859_1);
    // The é and the ö will fail to render because while this character exists in both character sets, they are encoded differently.
    // - So we should expect them to render incorrectly.
    // - See below, this is just here to validate why the above assertions are accurate.
    assertHexValue("é", "C3 A9", StandardCharsets.UTF_8);
    assertHexValue("Ã©", "C3 A9", StandardCharsets.ISO_8859_1);
    assertHexValue("ö", "C3 B6", StandardCharsets.UTF_8);
    assertHexValue("Ã¶", "C3 B6", StandardCharsets.ISO_8859_1);
  }

  @Test
  public void parseHeaderValue_unsupported_extended_charset_falls_back_to_utf8() {
    // Use case: An RFC 8187 extended parameter naming an unsupported charset is decoded as UTF-8 instead of failing.
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename*=bogus''foo.jpg"), new HTTPTools.HeaderValue("form-data", Map.of("filename", "foo.jpg")));
  }

  @Test
  public void parseHeaderValue() {
    assertEquals(HTTPTools.parseHeaderValue("text/plain; charset=iso8859-1"), new HTTPTools.HeaderValue("text/plain", Map.of("charset", "iso8859-1")));
    assertEquals(HTTPTools.parseHeaderValue("text/plain; charset=iso-8859-1"), new HTTPTools.HeaderValue("text/plain", Map.of("charset", "iso-8859-1")));
    assertEquals(HTTPTools.parseHeaderValue("text/plain; charset=iso8859-1; boundary=FOOBAR"), new HTTPTools.HeaderValue("text/plain", Map.of("boundary", "FOOBAR", "charset", "iso8859-1")));
    assertEquals(HTTPTools.parseHeaderValue("text/plain; charset=iso-8859-1; boundary=FOOBAR"), new HTTPTools.HeaderValue("text/plain", Map.of("boundary", "FOOBAR", "charset", "iso-8859-1")));
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename=foo.jpg"), new HTTPTools.HeaderValue("form-data", Map.of("filename", "foo.jpg")));
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename=\"foo.jpg\""), new HTTPTools.HeaderValue("form-data", Map.of("filename", "foo.jpg")));
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename*=UTF-8''foo.jpg"), new HTTPTools.HeaderValue("form-data", Map.of("filename", "foo.jpg")));
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename=ignore.jpg; filename*=UTF-8''foo.jpg"), new HTTPTools.HeaderValue("form-data", Map.of("filename", "foo.jpg")));
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename*=UTF-8'en'foo.jpg"), new HTTPTools.HeaderValue("form-data", Map.of("filename", "foo.jpg")));
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename=ignore.jpg; filename*=UTF-8'en'foo.jpg"), new HTTPTools.HeaderValue("form-data", Map.of("filename", "foo.jpg")));
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename*=ISO-8859-1''foo.jpg"), new HTTPTools.HeaderValue("form-data", Map.of("filename", "foo.jpg")));
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename*=ISO-8859-1'en'foo.jpg"), new HTTPTools.HeaderValue("form-data", Map.of("filename", "foo.jpg")));
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename=ignore.jpg; filename*=ISO-8859-1'en'foo.jpg"), new HTTPTools.HeaderValue("form-data", Map.of("filename", "foo.jpg")));

    String iso = "åpple";
    String utf = "😁";

    // Encoded
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename*=ISO8859-1'en'" + URLEncoder.encode(iso, StandardCharsets.ISO_8859_1)), new HTTPTools.HeaderValue("form-data", Map.of("filename", iso)));
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename*=ISO-8859-1'en'" + URLEncoder.encode(iso, StandardCharsets.ISO_8859_1)), new HTTPTools.HeaderValue("form-data", Map.of("filename", iso)));
    assertEquals(HTTPTools.parseHeaderValue("form-data; filename*=UTF-8'en'" + URLEncoder.encode(utf, StandardCharsets.UTF_8)), new HTTPTools.HeaderValue("form-data", Map.of("filename", utf)));

    // Edge cases
    assertEquals(HTTPTools.parseHeaderValue("value; list=a; b; another=param"), new HTTPTools.HeaderValue("value", Map.of("another", "param", "b", "", "list", "a")));
    assertEquals(HTTPTools.parseHeaderValue("value; list=a; b=; another=param"), new HTTPTools.HeaderValue("value", Map.of("another", "param", "b", "", "list", "a")));
    assertEquals(HTTPTools.parseHeaderValue("value; list=\"a;b\"; another=param"), new HTTPTools.HeaderValue("value", Map.of("another", "param", "list", "a;b")));
    assertEquals(HTTPTools.parseHeaderValue("value; list=\"a\";"), new HTTPTools.HeaderValue("value", Map.of("list", "a")));
    assertEquals(HTTPTools.parseHeaderValue("value; list*"), new HTTPTools.HeaderValue("value", Map.of("list", "")));
    assertEquals(HTTPTools.parseHeaderValue("value;"), new HTTPTools.HeaderValue("value", Map.of()));
    assertEquals(HTTPTools.parseHeaderValue("value; "), new HTTPTools.HeaderValue("value", Map.of()));
    assertEquals(HTTPTools.parseHeaderValue("value; f"), new HTTPTools.HeaderValue("value", Map.of("f", "")));
    assertEquals(HTTPTools.parseHeaderValue("value;  f"), new HTTPTools.HeaderValue("value", Map.of("f", "")));
    assertEquals(HTTPTools.parseHeaderValue("value; f="), new HTTPTools.HeaderValue("value", Map.of("f", "")));
    assertEquals(HTTPTools.parseHeaderValue("value;  f="), new HTTPTools.HeaderValue("value", Map.of("f", "")));
    assertEquals(HTTPTools.parseHeaderValue("value; f=f"), new HTTPTools.HeaderValue("value", Map.of("f", "f")));
    assertEquals(HTTPTools.parseHeaderValue("value; f =f"), new HTTPTools.HeaderValue("value", Map.of("f ", "f")));
    assertEquals(HTTPTools.parseHeaderValue("value; f= f"), new HTTPTools.HeaderValue("value", Map.of("f", " f")));
  }

  @Test(dataProvider = "contentEncoding")
  public void parsePreamble(String contentEncoding) throws Exception {
    // Ensure that we can correctly read the preamble when the InputStream contains the next request.
    // - Optionally compress the body to ensure we can push back bytes on the preamble read w/out hosing it up.

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    String header = """
        GET / HTTP/1.1\r
        Host: localhost:42\r
        Connection: close\r
        Content-Encoding: {contentEncoding}\r
        Content-Length: {contentLength}\r
        Header1: Value1\r
        Header2: Value2\r
        Header3: Value3\r
        Header4: Value4\r
        Header5: Value5\r
        Header6: Value6\r
        Header7: Value7\r
        Header8: Value8\r
        Header9: Value9\r
        Header10: Value10\r
        \r
        """.replace("{contentEncoding}", contentEncoding);

    // Now add the body, optionally compressed
    String body = "These pretzels are making me thirsty. These pretzels are making me thirsty. These pretzels are making me thirsty.";
    byte[] bodyBytes = body.getBytes(StandardCharsets.UTF_8);
    int uncompressedBodyLength = bodyBytes.length;
    bodyBytes = compressUsingContentEncoding(bodyBytes, contentEncoding);

    header = header.replace("{contentLength}", bodyBytes.length + "");
    out.write(header.getBytes(StandardCharsets.UTF_8));
    out.write(bodyBytes);

    // Now add part of the next request
    String nextRequest = "GET / HTTP/1.1\n\r";
    byte[] nextRequestBytes = nextRequest.getBytes(StandardCharsets.UTF_8);
    out.write(nextRequestBytes);

    // Fixed length body with the start of the next request in the buffer
    byte[] payload = out.toByteArray();
    int bytesAvailable = payload.length;

    // Ensure the request buffer size will contain the entire request.
    HTTPServerConfiguration configuration = new HTTPServerConfiguration().withRequestBufferSize(bytesAvailable + 100);

    ByteArrayInputStream is = new ByteArrayInputStream(payload);
    PushbackInputStream pushbackInputStream = new PushbackInputStream(is, null);

    HTTPRequest httpRequest = new HTTPRequest();
    byte[] requestBuffer = new byte[configuration.getRequestBufferSize()];

    HTTPTools.parseRequestPreamble(pushbackInputStream, 128 * 1024, httpRequest, requestBuffer, () -> {
    });

    // Ensure we parsed the request and that the right number of bytes is left over
    assertEquals(httpRequest.getMethod(), HTTPMethod.GET);
    assertEquals(httpRequest.getHost(), "localhost");
    assertEquals(httpRequest.getPort(), 42);
    assertEquals(httpRequest.getContentLength(), bodyBytes.length);
    assertEquals(httpRequest.getHeaders().size(), contentEncoding.isEmpty() ? 13 : 14);
    assertEquals(httpRequest.getHeader("Content-Encoding"), contentEncoding.isEmpty() ? null : contentEncoding);
    assertEquals(httpRequest.getHeader("Content-Length"), bodyBytes.length + "");
    assertEquals(httpRequest.getHeader("Connection"), "close");
    assertEquals(httpRequest.getHeader("Host"), "localhost:42");
    for (int i = 1; i <= 10; i++) {
      assertEquals(httpRequest.getHeader("Header" + i), "Value" + i);
    }

    // Expect that the body bytes and the next request have been pushed into the pushback buffer
    assertEquals(pushbackInputStream.getAvailableBufferedBytesRemaining(), bodyBytes.length + nextRequestBytes.length);

    // Read the remaining bytes for this request, we should still have some left over.
    HTTPInputStream httpInputStream = new HTTPInputStream(configuration, httpRequest, pushbackInputStream, -1);
    byte[] buffer = new byte[1024];
    int read = httpInputStream.read(buffer);
    assertEquals(read, uncompressedBodyLength);

    // Another read should return -1 because we are at the end of this request.
    int nextRead = httpInputStream.read(buffer);
    assertEquals(nextRead, -1);

    // The next read from the pushback which will be used by the next request should return the remaining bytes.
    assertEquals(pushbackInputStream.getAvailableBufferedBytesRemaining(), nextRequestBytes.length);
    int nextRequestRead = pushbackInputStream.read(buffer);
    // Expect that we are able to read the bytes for the next request header
    assertEquals(nextRequestRead, nextRequestBytes.length);
  }

  @Test
  public void parsePreamble_emptyLines_readObserver() throws Exception {
    // Use case: Reads that deliver only empty lines before the request line do not call the read observer. It is called
    // once, when the first byte of the request line arrives, and the request and the bytes after it are handled as usual.
    var calls = new AtomicInteger();
    var callsBeforeEachRead = new ArrayList<Integer>();
    var reads = new ArrayDeque<>(List.of(
        "\r\n",
        "\r",
        "\n",
        "P",
        "OST / HTTP/1.1\r\nHost: localhost:42\r\nContent-Length: 5\r\n\r\nhelloGET"));

    // Each read returns the next scripted chunk and records how often the observer has been called so far.
    InputStream scripted = new InputStream() {
      @Override
      public int read() {
        throw new UnsupportedOperationException();
      }

      @Override
      public int read(byte[] b, int off, int len) {
        callsBeforeEachRead.add(calls.get());
        String next = reads.poll();
        if (next == null) {
          return -1;
        }

        byte[] bytes = next.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(bytes, 0, b, off, bytes.length);
        return bytes.length;
      }
    };

    PushbackInputStream pushbackInputStream = new PushbackInputStream(scripted, null);
    HTTPRequest httpRequest = new HTTPRequest();
    HTTPTools.parseRequestPreamble(pushbackInputStream, 128 * 1024, httpRequest, new byte[1024], calls::incrementAndGet);

    // The observer was not called by the reads of the empty lines, and was called by the first read of the request line.
    assertEquals(callsBeforeEachRead, List.of(0, 0, 0, 0, 1));
    assertEquals(calls.get(), 1);

    // The request was parsed, and the body and the start of the next request were pushed back.
    assertEquals(httpRequest.getMethod(), HTTPMethod.POST);
    assertEquals(httpRequest.getPath(), "/");
    assertEquals(httpRequest.getProtocol(), "HTTP/1.1");
    assertEquals(httpRequest.getHeader("Host"), "localhost:42");
    assertEquals(httpRequest.getContentLength(), 5L);
    assertEquals(new String(pushbackInputStream.readAllBytes(), StandardCharsets.US_ASCII), "helloGET");
  }

  @Test
  public void parsePreamble_emptyLines_limitSpansReads() throws Exception {
    // Use case: Empty lines are counted across reads. With every byte arriving in its own read, the most empty lines
    // allowed are skipped and the request is parsed, and one more is rejected.
    String request = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n";

    // The most empty lines allowed, one byte per read.
    byte[] allowed = ("\r\n".repeat(10) + request).getBytes(StandardCharsets.US_ASCII);
    var allowedStream = new PushbackInputStream(new MultipartStreamTest.TricklingInputStream(allowed), null);
    HTTPRequest httpRequest = new HTTPRequest();
    HTTPTools.parseRequestPreamble(allowedStream, 128 * 1024, httpRequest, new byte[1024], () -> {
    });
    assertEquals(httpRequest.getMethod(), HTTPMethod.GET);
    assertEquals(httpRequest.getPath(), "/");
    assertEquals(httpRequest.getHeader("Host"), "localhost");

    // One more than allowed, one byte per read.
    byte[] tooMany = ("\r\n".repeat(11) + request).getBytes(StandardCharsets.US_ASCII);
    var tooManyStream = new PushbackInputStream(new MultipartStreamTest.TricklingInputStream(tooMany), null);
    var e = expectThrows(ParseException.class, () -> HTTPTools.parseRequestPreamble(tooManyStream, 128 * 1024,
        new HTTPRequest(), new byte[1024], () -> {
        }));
    assertEquals(e.getMessage(), "Too many empty lines before the request line. Maximum [10]");
    assertEquals(e.getState(), "RequestMethodStart");
  }

  @Test(dataProvider = "rejectedBeforeRequestLine")
  public void parsePreamble_rejectedBeforeRequestLine(String why, String input, String message, String state) {
    // Use case: Bytes before the request line that are not an allowed empty line are rejected with a parse exception
    // that names the unexpected byte and the parser state that refused it, and the read observer is never called.
    var calls = new AtomicInteger();
    var inputStream = new PushbackInputStream(new ByteArrayInputStream(input.getBytes(StandardCharsets.US_ASCII)), null);

    var e = expectThrows(ParseException.class, () -> HTTPTools.parseRequestPreamble(inputStream, 128 * 1024,
        new HTTPRequest(), new byte[1024], calls::incrementAndGet));
    assertEquals(e.getMessage(), message, why);
    assertEquals(e.getState(), state, why);
    assertEquals(calls.get(), 0, why);
  }

  @DataProvider
  public Object[][] rejectedBeforeRequestLine() {
    String request = "GET / HTTP/1.1\r\nHost: localhost\r\n\r\n";
    return new Object[][]{
        // What precedes the request line, the input, the exception message, the parser state
        {"more empty lines than allowed", "\r\n".repeat(11) + request,
            "Too many empty lines before the request line. Maximum [10]", "RequestMethodStart"},
        {"a carriage return without a line feed", "\r" + request,
            "Unexpected character. Dec [71] Hex [47] Symbol [G] Parse state [RequestEmptyLineCR]", "RequestEmptyLineCR"},
        {"two carriage returns", "\r\r\n" + request,
            "Unexpected character. Dec [13] Hex [0D] Parse state [RequestEmptyLineCR]", "RequestEmptyLineCR"},
        {"a line feed without a carriage return", "\n" + request,
            "Unexpected character. Dec [10] Hex [0A] Parse state [RequestMethodStart]", "RequestMethodStart"},
        {"a tab", "\t" + request,
            "Unexpected character. Dec [9] Hex [09] Parse state [RequestMethodStart]", "RequestMethodStart"},
        {"a space after an empty line", "\r\n " + request,
            "Unexpected character. Dec [32] Hex [20] Symbol [ ] Parse state [RequestMethodStart]", "RequestMethodStart"}
    };
  }

  private void assertEncodedData(String actualValue, String expectedValue, Charset charset) {
    assertEncodedData(actualValue, expectedValue, charset, charset);
  }

  private void assertEncodedData(String actualValue, String expectedValue, Charset encodingCharset, Charset decodingCharset) {
    Map<String, List<String>> result = new HashMap<>(1);
    byte[] encoded = ("foo=" + actualValue).getBytes(encodingCharset);
    HTTPTools.parseEncodedData(encoded, 0, encoded.length, decodingCharset, result);
    assertEquals(result, Map.of("foo", List.of(expectedValue)), "Actual:\n" + ToString.toString(result));
  }

  private void assertHexValue(String s, String expected) {
    assertEquals(hex(s), expected);
  }

  private void assertHexValue(String s, String expected, Charset charset) {
    var trimmed = expected.trim();
    trimmed = trimmed.replaceAll(" +", " ");
    assertEquals(hex(s.getBytes(charset)), trimmed);
  }

  private void assertMaxConfiguredSize(String contentType, long maximumSize, Map<String, Long> maxRequestBodySize) {
    assertEquals(HTTPTools.getMaxRequestBodySize(contentType, maxRequestBodySize), maximumSize);
  }

  private String hex(byte[] bytes) {
    List<String> result = new ArrayList<>();
    for (byte b : bytes) {

      result.add(Integer.toHexString(0xFF & b).toUpperCase(Locale.ROOT));
    }
    return String.join(" ", result);
  }

  private String hex(String s) {
    List<String> result = new ArrayList<>();
    for (char ch : s.toCharArray()) {
      result.add(Integer.toHexString(ch).toUpperCase(Locale.ROOT));
    }
    return String.join(" ", result);
  }
}
