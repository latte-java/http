/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.io;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.ParseException;
import org.lattejava.http.io.PushbackInputStream;

import static org.testng.Assert.*;

public class ChunkedInputStreamTrailersTest {
  @Test
  public void trailer_after_zero_chunk_captured() throws Exception {
    String wire = "5\r\nhello\r\n0\r\nX-Checksum: abc123\r\nX-Other: 42\r\n\r\n";
    var pushback = new PushbackInputStream(new ByteArrayInputStream(wire.getBytes()), null);
    var chunked = new ChunkedInputStream(pushback, 1024, 1_000_000);

    byte[] body = chunked.readAllBytes();
    assertEquals(new String(body), "hello");

    Map<String, List<String>> trailers = chunked.getTrailers();
    assertEquals(trailers.get("x-checksum"), List.of("abc123"));
    assertEquals(trailers.get("x-other"), List.of("42"));
  }

  @Test
  public void no_trailers_returns_empty_map() throws Exception {
    String wire = "5\r\nhello\r\n0\r\n\r\n";
    var pushback = new PushbackInputStream(new ByteArrayInputStream(wire.getBytes()), null);
    var chunked = new ChunkedInputStream(pushback, 1024, 1_000_000);

    chunked.readAllBytes();
    assertTrue(chunked.getTrailers().isEmpty());
  }

  @Test
  public void forbidden_trailer_names_silently_dropped() throws Exception {
    // RFC 9110 §6.5.1: framing/auth/etc. headers are forbidden as trailers. ChunkedInputStream silently drops them.
    String wire = "5\r\nhello\r\n0\r\n" +
        "Content-Length: 100\r\n" +     // forbidden — framing
        "Authorization: secret\r\n" +    // forbidden — auth
        "X-Allowed: kept\r\n" +
        "\r\n";
    var pushback = new PushbackInputStream(new ByteArrayInputStream(wire.getBytes()), null);
    var chunked = new ChunkedInputStream(pushback, 1024, 1_000_000);

    chunked.readAllBytes();

    Map<String, List<String>> trailers = chunked.getTrailers();
    assertNull(trailers.get("content-length"), "Forbidden trailer Content-Length must be dropped");
    assertNull(trailers.get("authorization"), "Forbidden trailer Authorization must be dropped");
    assertEquals(trailers.get("x-allowed"), List.of("kept"), "Allowed trailer X-Allowed must be kept");
  }

  @Test(expectedExceptions = ParseException.class)
  public void strict_rejects_non_token_trailer_name() throws Exception {
    // A space in the trailer name is not a tchar; the strict FSM rejects it.
    String wire = "5\r\nhello\r\n0\r\nBad Name: x\r\n\r\n";
    var pushback = new PushbackInputStream(new ByteArrayInputStream(wire.getBytes()), null);
    new ChunkedInputStream(pushback, 1024, 1_000_000).readAllBytes();
  }

  @Test(expectedExceptions = ParseException.class)
  public void strict_rejects_control_byte_in_trailer_value() throws Exception {
    String wire = "5\r\nhello\r\n0\r\nX-A: a\u0007b\r\n\r\n";
    var pushback = new PushbackInputStream(new ByteArrayInputStream(wire.getBytes()), null);
    new ChunkedInputStream(pushback, 1024, 1_000_000).readAllBytes();
  }

  @Test
  public void trailers_split_across_buffer_reloads() throws Exception {
    // A 1-byte buffer forces the trailer block to be fed in many tiny slices; resumability must still work.
    String wire = "5\r\nhello\r\n0\r\nX-Checksum: abc123\r\nX-Other: 42\r\n\r\n";
    var pushback = new PushbackInputStream(new ByteArrayInputStream(wire.getBytes()), null);
    var chunked = new ChunkedInputStream(pushback, 1, 1_000_000);
    assertEquals(new String(chunked.readAllBytes()), "hello");
    assertEquals(chunked.getTrailers().get("x-checksum"), List.of("abc123"));
    assertEquals(chunked.getTrailers().get("x-other"), List.of("42"));
  }

  @Test
  public void trailer_section_limited_to_metadata_size() throws Exception {
    // Use case: A trailer section exactly at the metadata limit is accepted, and one byte more is rejected with a
    // request-headers-too-large error.
    String trailerSection = "X-Checksum: abc123\r\n\r\n";
    int limit = trailerSection.length();

    var atLimit = chunked("5\r\nhello\r\n0\r\n" + trailerSection, limit);
    assertEquals(new String(atLimit.readAllBytes()), "hello");
    assertEquals(atLimit.getTrailers().get("x-checksum"), List.of("abc123"));

    var overLimit = chunked("5\r\nhello\r\n0\r\n" + trailerSection, limit - 1);
    var e = expectThrows(RequestHeadersTooLargeException.class, overLimit::readAllBytes);
    assertEquals(e.getStatus(), 431);
    assertEquals(e.maximumRequestHeadersSize, limit - 1);
  }

  @Test
  public void chunk_extensions_count_toward_metadata_size() throws Exception {
    // Use case: Chunk extension bytes across all chunks count toward the same limit as trailers. A body at the limit is
    // accepted, one that goes over it in an extension is content too large, and one whose extensions leave too little
    // room for the trailer section is a request-headers-too-large error.
    String extension = ";name=value";
    String wire = "5" + extension + "\r\nhello\r\n5" + extension + "\r\nworld\r\n0\r\n\r\n";
    // Both extensions plus the trailer section's terminating CRLF.
    int limit = extension.length() * 2 + 2;

    assertEquals(new String(chunked(wire, limit).readAllBytes()), "helloworld");

    // The second extension goes one byte over.
    int extensionsOnly = extension.length() * 2;
    var tooLarge = expectThrows(ContentTooLargeException.class, () -> chunked(wire, extensionsOnly - 1).readAllBytes());
    assertEquals(tooLarge.getStatus(), 413);
    assertEquals(tooLarge.maximumRequestSize, extensionsOnly - 1);

    // The extensions fit exactly, and the trailer section goes over.
    var headersTooLarge = expectThrows(RequestHeadersTooLargeException.class, () -> chunked(wire, extensionsOnly).readAllBytes());
    assertEquals(headersTooLarge.getStatus(), 431);
  }

  @Test
  public void quoted_chunk_extensions_count_toward_metadata_size() throws Exception {
    // Use case: Quoted-string extension values and the whitespace around them count toward the metadata limit like any
    // other extension bytes.
    String extension = " ; name = \"a \\\" b\" ";
    String wire = "5" + extension + ";x\r\nhello\r\n0\r\n\r\n";
    // The extension, the trailing ";x", and the trailer section's terminating CRLF.
    int limit = extension.length() + 2 + 2;

    assertEquals(new String(chunked(wire, limit).readAllBytes()), "hello");
    // The extensions use the whole budget except one byte, so the trailer section's terminating CRLF goes over.
    expectThrows(RequestHeadersTooLargeException.class, () -> chunked(wire, limit - 1).readAllBytes());
    // One byte less, and the last extension byte goes over.
    expectThrows(ContentTooLargeException.class, () -> chunked(wire, limit - 3).readAllBytes());
  }

  @DataProvider(name = "smallChunkExtensions")
  public Object[][] smallChunkExtensions() {
    return new Object[][]{
        {";digest=" + "0123456789abcdef".repeat(4)},
        {";name=\"quoted value\""},
        {" ; flag"}
    };
  }

  @Test(dataProvider = "smallChunkExtensions")
  public void chunk_extension_on_every_chunk_not_limited_across_body(String extension) throws Exception {
    // Use case: A body whose chunks each carry a small extension is read in full, even when the extensions of all of
    // its chunks add up to more than the metadata limit.
    String data = "0123456789abcdef".repeat(16);
    int chunks = 100;
    var wire = new StringBuilder();
    for (int i = 0; i < chunks; i++) {
      wire.append(Integer.toHexString(data.length())).append(extension).append("\r\n").append(data).append("\r\n");
    }
    wire.append("0\r\n\r\n");

    // The limit holds the extension of any one chunk several times over. Together they are many times the limit.
    int limit = extension.length() * 4;
    byte[] body = chunked(wire.toString(), limit).readAllBytes();
    assertEquals(new String(body, StandardCharsets.US_ASCII), data.repeat(chunks));
  }

  @Test
  public void chunk_extensions_do_not_count_toward_trailer_limit() throws Exception {
    // Use case: Chunk extension bytes don't use up the limit on the trailer section. A trailer section exactly at the
    // limit is accepted after chunks that carry extensions.
    String trailerSection = "X-Checksum: abc123\r\n\r\n";
    String wire = "5;name=value\r\nhello\r\n5;name=value\r\nworld\r\n0\r\n" + trailerSection;
    var chunked = chunked(wire, trailerSection.length());

    assertEquals(new String(chunked.readAllBytes(), StandardCharsets.US_ASCII), "helloworld");
    assertEquals(chunked.getTrailers(), Map.of("x-checksum", List.of("abc123")));
  }

  @Test
  public void metadata_size_unlimited() throws Exception {
    // Use case: With no metadata limit, a trailer section far larger than any read buffer is accepted.
    String value = "a".repeat(64 * 1024);
    var chunked = chunked("5\r\nhello\r\n0\r\nX-Big: " + value + "\r\n\r\n", -1);
    assertEquals(new String(chunked.readAllBytes()), "hello");
    assertEquals(chunked.getTrailers().get("x-big"), List.of(value));
  }

  private ChunkedInputStream chunked(String wire, int maxMetadataSize) {
    var pushback = new PushbackInputStream(new ByteArrayInputStream(wire.getBytes(StandardCharsets.US_ASCII)), null);
    return new ChunkedInputStream(pushback, 1024, 1_000_000, maxMetadataSize);
  }
}
