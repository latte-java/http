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
    assertEquals(e.getMessage(), "The maximum size of the trailer section in a chunked request body has been exceeded. The maximum size is [" + (limit - 1) + "] bytes.");
  }

  @DataProvider(name = "chunkExtensionDebts")
  public Object[][] chunkExtensionDebts() {
    String extension = ";name=value";
    String bigChunk = "a".repeat(1024);
    String longExtension = ";name=" + "a".repeat(3000);
    return new Object[][]{
        // Wire, read buffer size, expected body, the most the extension bytes run ahead of the data bytes.
        // One extension, nothing owed before it.
        {"5" + extension + "\r\nhello\r\n0\r\n\r\n", 1024, "hello", 11},
        // A quoted value with an escaped quote, and the whitespace around the separators.
        {"5 ; name = \"a \\\" b\" ;x\r\nhello\r\n0\r\n\r\n", 1024, "hello", 21},
        // Chunks smaller than their extension: each chunk pays part of it and the rest carries over.
        {("2" + extension + "\r\nhi\r\n").repeat(3) + "0\r\n\r\n", 1024, "hihihi", 29},
        // The same, with every byte arriving in its own read.
        {("2" + extension + "\r\nhi\r\n").repeat(3) + "0\r\n\r\n", 1, "hihihi", 29},
        // A large chunk with no extension earns no credit for the extension that follows it.
        {"400\r\n" + bigChunk + "\r\n1" + extension + "\r\nx\r\n0\r\n\r\n", 1024, bigChunk + "x", 11},
        // An extension on the last chunk, which has no data to pay for it.
        {"5\r\nhello\r\n0" + extension + "\r\n\r\n", 1024, "hello", 11},
        // An extension on the last chunk on top of what an earlier chunk left unpaid.
        {"2" + extension + "\r\nhi\r\n0" + extension + "\r\n\r\n", 1024, "hi", 20},
        // An extension several times longer than the read buffer.
        {"5" + longExtension + "\r\nhello\r\n0\r\n\r\n", 1024, "hello", 3006}
    };
  }

  @Test(dataProvider = "chunkExtensionDebts")
  public void chunk_extensions_limited_by_how_far_they_run_ahead_of_data(String wire, int bufferSize, String expectedBody,
                                                                         int debt) throws Exception {
    // Use case: Chunk data pays for extension bytes one for one and the unpaid rest carries over to the next chunk. A
    // body whose unpaid extension bytes peak exactly at the limit is read in full, and with a limit one byte lower it
    // is rejected as content too large.
    byte[] body = chunked(wire, bufferSize, debt).readAllBytes();
    assertEquals(new String(body, StandardCharsets.US_ASCII), expectedBody);

    var e = expectThrows(ContentTooLargeException.class, () -> chunked(wire, bufferSize, debt - 1).readAllBytes());
    assertEquals(e.getStatus(), 413);
    assertEquals(e.maximumRequestSize, debt - 1);
    assertEquals(e.getMessage(), "The chunk extensions in a chunked request body are too large for the amount of body data received. Extension bytes may run ahead of body data bytes by at most [" + (debt - 1) + "] bytes.");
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
  public void chunk_extension_on_every_chunk_paid_for_by_chunk_data(String extension) throws Exception {
    // Use case: A body whose chunks each carry an extension smaller than their data is read in full however many
    // chunks it has, even when the extensions of all of its chunks add up to more than the metadata limit.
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
    // limit is accepted after chunks that carry extensions, and one byte over it is a request-headers-too-large error.
    String trailerSection = "X-Checksum: abc123\r\n\r\n";
    String wire = "5;name=value\r\nhello\r\n5;name=value\r\nworld\r\n0\r\n" + trailerSection;
    int limit = trailerSection.length();

    var atLimit = chunked(wire, limit);
    assertEquals(new String(atLimit.readAllBytes(), StandardCharsets.US_ASCII), "helloworld");
    assertEquals(atLimit.getTrailers(), Map.of("x-checksum", List.of("abc123")));

    var e = expectThrows(RequestHeadersTooLargeException.class, () -> chunked(wire, limit - 1).readAllBytes());
    assertEquals(e.getStatus(), 431);
    assertEquals(e.maximumRequestHeadersSize, limit - 1);
  }

  @Test
  public void chunk_extensions_unlimited() throws Exception {
    // Use case: With no metadata limit, one-byte chunks that each carry an extension far larger than any read buffer
    // are accepted, on data chunks and on the last chunk.
    String extension = ";name=" + "a".repeat(64 * 1024);
    String wire = ("1" + extension + "\r\nx\r\n").repeat(8) + "0" + extension + "\r\n\r\n";

    // The limit turned off.
    assertEquals(new String(chunked(wire, -1).readAllBytes(), StandardCharsets.US_ASCII), "xxxxxxxx");

    // The constructor that takes no limit.
    var noLimitArgument = new ChunkedInputStream(pushback(wire), 1024, 1_000_000);
    assertEquals(new String(noLimitArgument.readAllBytes(), StandardCharsets.US_ASCII), "xxxxxxxx");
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
    return chunked(wire, 1024, maxMetadataSize);
  }

  private ChunkedInputStream chunked(String wire, int bufferSize, int maxMetadataSize) {
    return new ChunkedInputStream(pushback(wire), bufferSize, 1_000_000, maxMetadataSize);
  }

  private PushbackInputStream pushback(String wire) {
    return new PushbackInputStream(new ByteArrayInputStream(wire.getBytes(StandardCharsets.US_ASCII)), null);
  }
}
