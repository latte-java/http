/*
 * Copyright (c) 2022-2026, FusionAuth, All Rights Reserved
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
package org.lattejava.http.tests.io;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.ParseException;
import org.lattejava.http.io.PushbackInputStream;
import org.lattejava.http.tests.util.*;

import static org.testng.Assert.*;

/**
 * @author Brian Pontarelli
 */
@SuppressWarnings("ResultOfMethodCallIgnored")
@Test
public class ChunkedInputStreamTest {
  @Test
  public void bufferOverrunNonZeroOffset() {
    // The offset plus the length runs past the end of the destination. One 20-byte chunk.
    var inputStream = newStream("14\r\nABCDEFGHIJKLMNOPQRST\r\n0\r\n\r\n");
    var destination = new byte[10];

    expectThrows(IndexOutOfBoundsException.class, () -> inputStream.read(destination, 1, 19));
  }

  @Test
  public void bufferOverrunZeroOffset() {
    // The length is larger than the destination. One 20-byte chunk.
    var inputStream = newStream("14\r\nABCDEFGHIJKLMNOPQRST\r\n0\r\n\r\n");
    var destination = new byte[10];

    expectThrows(IndexOutOfBoundsException.class, () -> inputStream.read(destination, 0, 20));
  }

  @Test
  public void chunkDataNotFollowedByCRLF() {
    // Use case: Chunk data that runs past the declared chunk size instead of ending in CRLF is rejected as a parse
    // error.
    var e = expectThrows(ParseException.class, () -> newStream("3\r\nABCX\r\n0\r\n\r\n").readAllBytes());
    assertEquals(e.getState(), "Chunk");
  }

  @Test
  public void chunkDataFollowedByCRWithoutLF() {
    // Use case: A carriage return after chunk data that is not followed by a line feed is rejected as a parse error.
    var e = expectThrows(ParseException.class, () -> newStream("3\r\nABC\rX0\r\n\r\n").readAllBytes());
    assertEquals(e.getState(), "ChunkCR");
  }

  @DataProvider
  public Object[][] invalidChunkExtensions() {
    return new Object[][]{
        // Chunk size line, the parser state that rejects it
        {"3;@", "ChunkExtensionStart"},
        {"3;foo bar", "ChunkExtensionNameBWS"},       // a second token after a name without = or ;
        {"3;foo@", "ChunkExtensionName"},
        {"3;foo=@", "ChunkExtensionValueSep"},
        {"3;foo=bar baz", "ChunkExtensionBWS"},       // a second token after a value without ;
        {"3;foo\rX", "ChunkExtensionCR"},
        {"3;foo=\"bar", "ChunkExtensionQuotedValue"},  // unterminated quoted-string
        {"3;foo=\"a\u0001b\"", "ChunkExtensionQuotedValue"}, // control character inside the quotes
        {"3;foo=\"a\"b", "ChunkExtensionQuotedValueEnd"},  // characters after the closing quote
        {"3 ", "ChunkExtensionBWS"},                   // whitespace after the size without an extension
        {"3;foo ", "ChunkExtensionNameBWS"},           // whitespace after a name without = or ;
        {"3;;foo", "ChunkExtensionStart"},             // an empty name before another extension
        {"3;=bar", "ChunkExtensionStart"},             // a value without a name
    };
  }

  @DataProvider(name = "emptyChunkExtensionParts")
  public Object[][] emptyChunkExtensionParts() {
    return new Object[][]{
        {"3;"},           // no name after the separator
        {"3; "},          // only whitespace after the separator
        {"3;foo;"},       // an empty name after another extension
        {"3;foo=bar;"},   // an empty name after an extension with a value
        {"3;foo="},       // no value after the equals
        {"3;foo= "},      // only whitespace after the equals
        {"3;foo=;bar"},   // an empty value before another extension
        {"3;foo;bar="},   // an empty value on a later extension
    };
  }

  @Test(dataProvider = "emptyChunkExtensionParts")
  public void emptyChunkExtensionPartsAreAccepted(String sizeLine) throws Exception {
    // Use case: A chunk extension with an empty name at the end of the line, or an equals sign with no value after it,
    // is accepted and discarded, and the body is read intact. This pins behavior that is looser than the grammar, which
    // requires a token name and a token or quoted-string value. It could be tightened to a parse error.
    // Spec: RFC 9112 §7.1.1.
    assertEquals(new String(newStream(sizeLine + "\r\nABC\r\n0\r\n\r\n").readAllBytes(), StandardCharsets.UTF_8), "ABC");
  }

  @Test(dataProvider = "invalidChunkExtensions")
  public void invalidChunkExtension(String sizeLine, String expectedState) {
    // Use case: A chunk extension containing a character the extension grammar does not allow is rejected as a parse
    // error raised by the state that saw the character.
    // Spec: RFC 9112 §7.1.1.
    var e = expectThrows(ParseException.class, () -> newStream(sizeLine + "\r\nABC\r\n0\r\n\r\n").readAllBytes());
    assertEquals(e.getState(), expectedState);
  }

  @Test
  public void chunkSizeOneOverConfiguredMaxIsRejected() {
    // Use case: A chunk one byte larger than the configured maximum chunk size is rejected before its data is read.
    var body = "11\r\n" + "A".repeat(17) + "\r\n0\r\n\r\n";
    var pushback = new PushbackInputStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), null);
    var inputStream = new ChunkedInputStream(pushback, 1024, 16);

    var e = expectThrows(ChunkException.class, inputStream::readAllBytes);
    assertEquals(e.getMessage(), "Chunk size [17] exceeds the configured maximum of [16] bytes.");
  }

  @Test
  public void chunkExtensions() throws Exception {
    // Use case: Chunk extensions with and without token values, alone and in sequence, on data chunks and on the last
    // chunk, are accepted and discarded so the body is read intact.
    // Spec: RFC 9112 §7.1.1.
    withBody(
        """
            3;foo=bar\r
            Hi \r
            4;foo\r
            mom!\r
            3;foo;bar\r
             Lo\r
            2;foo;bar=baz\r
            ok\r
            2;foo=bar;baz\r
             n\r
            5;foo=bar;bar=baz\r
            o ext\r
            2;a;b;c=d;e\r
            en\r
            4\r
            sion\r
            2;foo="";bar\r
            s!\r
            0;foo=bar;bar\r
            \r
            """)
        .assertResult("Hi mom! Look no extensions!")
        .assertLeftOverBytes(0);
  }

  @Test
  public void chunkExtensionsQuotedStringAndWhitespace() throws Exception {
    // Use case: Quoted-string extension values, including escaped characters, and whitespace around the separators are
    // accepted and discarded so the body is read intact.
    // Spec: RFC 9112 §7.1.1.
    withBody(
        """
            3;foo="bar baz"\r
            Hi \r
            4;a="x\\"y\\\\";b=c\r
            mom!\r
            3 ;foo\r
             Lo\r
            2; foo = bar ;baz\r
            ok\r
            1\t;\tfoo\t=\t"v" ; bar\r
            !\r
            0;last=""\r
            \r
            """)
        .assertResult("Hi mom! Look!")
        .assertLeftOverBytes(0);
  }

  @Test
  public void chunkSizeAtConfiguredMaxIsAccepted() throws Exception {
    // Exactly at the boundary — 16 bytes with maxChunkSize=16. Should be accepted.
    var body = "10\r\n" + "A".repeat(16) + "\r\n0\r\n\r\n";
    var pushback = new PushbackInputStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), null);
    var inputStream = new ChunkedInputStream(pushback, 1024, 16);

    byte[] result = inputStream.readAllBytes();
    assertEquals(new String(result, StandardCharsets.UTF_8), "A".repeat(16));
  }

  @Test
  public void chunkSizeExceedsConfiguredMax() throws Exception {
    // Chunk size is valid hex (4 chars, fits in int) but exceeds the configured 1 KB max. Rejected before any body bytes would have been
    // copied out so an attacker cannot force the server to allocate or buffer an oversized chunk.
    var body = "10000\r\n" + "A".repeat(65536) + "\r\n0\r\n\r\n";
    var pushback = new PushbackInputStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), null);
    var inputStream = new ChunkedInputStream(pushback, 1024, 1024);

    try {
      inputStream.readAllBytes();
      fail("Expected ChunkException for chunk size exceeding configured maximum.");
    } catch (ChunkException expected) {
      assertTrue(expected.getMessage().contains("exceeds the configured maximum"), "Unexpected message: " + expected.getMessage());
      assertTrue(expected.getMessage().contains("[65536]"));
      assertTrue(expected.getMessage().contains("[1024]"));
    }
  }

  @Test
  public void chunkSizeHexAtMaxLengthIsAccepted() throws Exception {
    // 7-character hex is the largest accepted length. Use leading zeros so the parsed value is a small chunk (1 byte) we can actually
    // read, confirming the parser accepts the 7th-char case without tripping the "exceeds the maximum length" guard.
    var body = "0000001\r\nA\r\n0\r\n\r\n";
    var pushback = new PushbackInputStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), null);
    var inputStream = new ChunkedInputStream(pushback, 1024, 1024 * 1024);

    byte[] result = inputStream.readAllBytes();
    assertEquals(new String(result, StandardCharsets.UTF_8), "A");
  }

  @Test
  public void chunkSizeHexTooLong() throws Exception {
    // 8 hex characters — would parse to a value that could wrap to negative or collide with 0 after int-cast. Reject at the 8th hex char
    // before parsing, which also closes the Vuln 2 smuggling primitive (a 0x100000000 hex value casting to 0 and being treated as the
    // terminator chunk).
    var body = "100000000\r\n"; // 9 hex chars; the 8th will trigger the cap
    var pushback = new PushbackInputStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), null);
    var inputStream = new ChunkedInputStream(pushback, 1024, 1024 * 1024);

    try {
      inputStream.readAllBytes();
      fail("Expected ChunkException for over-long chunk size hex.");
    } catch (ChunkException expected) {
      assertTrue(expected.getMessage().contains("exceeds the maximum length"), "Unexpected message: " + expected.getMessage());
    }
  }

  @Test
  public void crossChunkReadDoesNotOverflowDestination() throws IOException {
    // Two chunks of 3 and 5 bytes. A 5-byte read takes all of the first chunk and 2 bytes of the second.
    var inputStream = newStream("3\r\nABC\r\n5\r\nDEFGH\r\n0\r\n\r\n");
    var destination = new byte[5];

    assertEquals(inputStream.read(destination, 0, 5), 5);
    assertEquals(new String(destination, StandardCharsets.UTF_8), "ABCDE");
  }

  @Test
  public void destinationSmallerThanChunk() throws IOException {
    // One 20-byte chunk read through a 10-byte destination.
    var inputStream = newStream("14\r\nABCDEFGHIJKLMNOPQRST\r\n0\r\n\r\n");
    var destination = new byte[10];

    // First half of the chunk
    assertEquals(inputStream.read(destination, 0, 10), 10);
    assertEquals(new String(destination, StandardCharsets.UTF_8), "ABCDEFGHIJ");

    // Second half in two reads. The second read starts at an offset that is equal to its length, which used to report a
    // false end of stream.
    assertEquals(inputStream.read(destination, 0, 5), 5);
    assertEquals(inputStream.read(destination, 5, 5), 5);
    assertEquals(new String(destination, StandardCharsets.UTF_8), "KLMNOPQRST");

    // The body is exhausted
    assertEquals(inputStream.read(destination, 0, 10), -1);
  }

  @Test
  public void multipleChunks() throws Exception {
    withBody("""
        A\r
        1234567890\r
        14\r
        12345678901234567890\r
        1E\r
        123456789012345678901234567890\r
        0\r
        \r
        """
    ).assertResult("123456789012345678901234567890123456789012345678901234567890")
     .assertLeftOverBytes(0)
     .assertNextRead(ChunkedInputStream::read, -1);
  }

  @Test
  public void nextRequestLargerThanTheChunkedBuffer() throws IOException {
    // Use case: When the bytes pushed back ahead of a chunked body hold the whole body and more of the next request
    // than the chunked buffer can take, the body is read in full and the next request is still read intact and in
    // order.
    byte[] body = "5\r\nhello\r\n0\r\n\r\n".getBytes(StandardCharsets.UTF_8);
    byte[] nextRequest = new byte[6000];
    for (int i = 0; i < nextRequest.length; i++) {
      nextRequest[i] = (byte) ('a' + (i % 26));
    }

    // The preamble parser pushes back everything it read past the headers.
    byte[] leftOver = Arrays.copyOf(body, body.length + nextRequest.length);
    System.arraycopy(nextRequest, 0, leftOver, body.length, nextRequest.length);
    var pushback = new PushbackInputStream(new ByteArrayInputStream(new byte[0]), null);
    pushback.push(leftOver, 0, leftOver.length);

    // The chunked buffer is smaller than the pushed-back bytes, so some are still unread when the body ends.
    var inputStream = new ChunkedInputStream(pushback, 2048, 1024 * 1024);
    var destination = new byte[1024];
    assertEquals(inputStream.read(destination), 5);
    assertEquals(new String(destination, 0, 5, StandardCharsets.UTF_8), "hello");
    assertEquals(inputStream.read(destination), -1);

    // Every byte of the next request is still there.
    assertEquals(pushback.getAvailableBufferedBytesRemaining(), nextRequest.length);
    assertEquals(pushback.readNBytes(nextRequest.length), nextRequest);
  }

  @Test
  public void nonZeroOffset() throws IOException {
    // Two chunks of 10 and 5 bytes. The offset only moves where the bytes land in the destination; it must not reduce how
    // many bytes are read.
    var inputStream = newStream("a\r\nABCDEFGHIJ\r\n5\r\nKLMNO\r\n0\r\n\r\n");
    var destination = new byte[25];

    int read = inputStream.read(destination, 10, 15);
    assertEquals(read, 15);
    assertEquals(new String(destination, 10, read, StandardCharsets.UTF_8), "ABCDEFGHIJKLMNO");

    // Nothing was written before the offset
    assertEquals(Arrays.copyOfRange(destination, 0, 10), new byte[10]);
  }

  @Test
  public void ok() throws Exception {
    withBody(
        """
            3\r
            Hi \r
            4\r
            mom!\r
            0\r
            \r
            """
    ).assertResult("Hi mom!")
     .assertLeftOverBytes(0);
  }

  @Test
  public void partialChunks() throws IOException {
    var buf = new byte[1024];
    var inputStream = new ChunkedInputStream(withParts(
        """
            A\r
            12345678""",
        """
            90\r
            14\r
            12345678901234567890\r
            1E\r
            123456789012345678901234567890\r
            0\r
            \r
            """), 1024, 1024 * 1024);
    // All chunks will be read on the first attempt because the buffer is large enough
    assertEquals(inputStream.read(buf), 60);
    var result = new String(buf, 0, 60);
    assertEquals(result, "123456789012345678901234567890123456789012345678901234567890");
    assertEquals(inputStream.read(), -1);
  }

  @Test
  public void partialHeader() throws IOException {
    var buf = new byte[1024];
    var inputStream = new ChunkedInputStream(withParts(
        """
            A\r
            1234567890\r
            14""",
        """
            \r
            12345678901234567890\r
            0\r
            \r
            """), 1024, 1024 * 1024);

    // All chunks will be read on the first attempt because the buffer is large enough
    assertEquals(inputStream.read(buf), 30);
    var result = new String(buf, 0, 30);
    assertEquals(result, "123456789012345678901234567890");
    assertEquals(inputStream.read(buf), -1);
  }

  @Test
  public void trailers() throws Exception {
    // It isn't clear if any HTTP server actually users or supports trailers. But, the spec indicates we should at least ignore them.
    // - https://www.rfc-editor.org/rfc/rfc2616.html#section-3.6.1
    withBody(
        """
            30\r
            There is no fate but what we make for ourselves.\r
            12\r
            
              - Sarah Connor
            \r
            0\r
            Judgement-Day: August 29, 1997 2:14 AM EDT\r
            \r
            """)
        .assertResult("""
            There is no fate but what we make for ourselves.
              - Sarah Connor
            """)
        // If we correctly read to the end of the InputStream we should not have any bytes left over in the PushbackInputStream
        .assertLeftOverBytes(0);
  }

  @Test(timeOut = 5000)
  public void truncatedBodyThrowsInsteadOfLooping() {
    // The client declares a 5-byte chunk but the stream reaches EOF after only 3 bytes and never sends the terminating
    // 0\r\n\r\n. A ByteArrayInputStream returns -1 on every read once drained — the same behavior as a socket whose peer
    // half-closed the write side. Before the fix the main read loop never checks for delegate.read() == -1, so it spins
    // forever calling read() and burning 100% CPU (the timeOut guard turns that hang into a test failure). After the fix a
    // truncated body is rejected as a parse error, mirroring the EOF guard already present in parseTrailers().
    var body = "5\r\nabc";
    var pushback = new PushbackInputStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), null);
    var inputStream = new ChunkedInputStream(pushback, 1024, 1024 * 1024);

    try {
      inputStream.readAllBytes();
      fail("Expected ParseException for a truncated chunked body.");
    } catch (ParseException expected) {
      assertTrue(expected.getMessage().contains("Unexpected end of stream"), "Unexpected message: " + expected.getMessage());
    } catch (IOException e) {
      fail("Expected ParseException, not IOException: " + e.getMessage());
    }
  }

  @Test
  public void zeroLength() throws IOException {
    // The InputStream contract: a zero length reads nothing and returns 0, even when the stream has no data.
    assertEquals(newStream("").read(new byte[0], 0, 0), 0);

    // The same holds part way through a body, and the next read still returns the data.
    var inputStream = newStream("3\r\nABC\r\n0\r\n\r\n");
    var destination = new byte[3];
    assertEquals(inputStream.read(destination, 0, 0), 0);
    assertEquals(inputStream.read(destination, 0, 3), 3);
    assertEquals(new String(destination, StandardCharsets.UTF_8), "ABC");
  }

  private ChunkedInputStream newStream(String body) {
    var pushback = new PushbackInputStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), null);
    return new ChunkedInputStream(pushback, 2048, 1024 * 1024);
  }

  private Builder withBody(String body) {
    return new Builder().withBody(body);
  }

  private PushbackInputStream withParts(String... parts) {
    return new PushbackInputStream(new PieceMealInputStream(parts), null);
  }

  @SuppressWarnings("UnusedReturnValue")
  private static class Builder {
    public String body;

    public ChunkedInputStream chunkedInputStream;

    public PushbackInputStream pushbackInputStream;

    /**
     * Used to ensure the parser worked correctly and was able to read to the end of the encoded body.
     *
     * @param expected the number of expected bytes that were over-read.
     * @return this.
     */
    public Builder assertLeftOverBytes(int expected) throws IOException {
      int actual = pushbackInputStream.getAvailableBufferedBytesRemaining();
      if (actual != expected) {
        if (actual > 0) {
          byte[] leftOverBytes = new byte[actual];
          int leftOverRead = pushbackInputStream.read(leftOverBytes);
          // No reason to think these would not be equal... but they better be.
          assertEquals(leftOverBytes.length, leftOverRead);
          assertEquals(actual, expected, "\nHere is what was left over in the buffer\n[" + new String(leftOverBytes) + "]");
        }
      }

      return this;
    }

    public Builder assertNextRead(ThrowingFunction<ChunkedInputStream, Integer> function, int expected) throws Exception {
      var result = function.apply(chunkedInputStream);
      assertEquals(result, expected);
      return this;
    }

    public Builder assertResult(String expected) throws IOException {
      pushbackInputStream = new PushbackInputStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)), null);
      chunkedInputStream = new ChunkedInputStream(pushbackInputStream, 2048, 1024 * 1024);

      String actual = new String(chunkedInputStream.readAllBytes(), StandardCharsets.UTF_8);
      assertEquals(actual, expected);
      return this;
    }

    public Builder withBody(String body) {
      this.body = body;
      return this;
    }
  }

  private static class PieceMealInputStream extends InputStream {
    private final byte[][] parts;

    private int partsIndex;

    private int subPartIndex = 0;

    public PieceMealInputStream(String... parts) {
      this.parts = new byte[parts.length][];
      for (int i = 0; i < parts.length; i++) {
        String part = parts[i];
        this.parts[i] = part.getBytes();
      }
    }

    @Override
    public int read() {
      throw new IllegalStateException("Unexpected call to read()");
    }

    @Override
    public int read(byte[] b, int off, int len) {
      if (partsIndex >= parts.length) {
        return -1;
      }

      // We may only read part way through one of the parts.
      // If we didn't read all the way through, use the subPartIndex
      int read = Math.min(parts[partsIndex].length - subPartIndex, b.length);
      System.arraycopy(parts[partsIndex], 0, b, 0, read);
      if (read < parts[partsIndex].length - subPartIndex) {
        subPartIndex = read;
      } else {
        partsIndex++;
      }

      return read;
    }

    @Override
    public int read(byte[] b) {
      throw new IllegalStateException("Unexpected call to read(byte[] b)");
    }
  }
}
