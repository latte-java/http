/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.io;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import static org.testng.Assert.*;

/**
 * Unit tests for {@link ChunkedOutputStream} pure data-chunk framing. Trailer emission and the chunk terminator are
 * now the responsibility of {@code HTTP1OutputProtocol.commitTrailers()} — tested at the server-level trailers
 * integration tests — so this class only verifies data-chunk framing and the no-op close behavior.
 */
public class ChunkedOutputStreamTrailersTest {
  @Test
  public void data_chunk_framing_writes_hex_length_crlf_data_crlf() throws Exception {
    var sink = new ByteArrayOutputStream();
    var chunked = new ChunkedOutputStream(sink, new byte[16], new FastByteArrayOutputStream(256, 64));
    chunked.write("hello".getBytes());
    chunked.close();

    // close() flushes the final buffered data chunk but does NOT write any terminator.
    String wire = sink.toString(StandardCharsets.US_ASCII);
    // "hello" is 5 bytes → hex "5"
    assertTrue(wire.startsWith("5\r\nhello\r\n"), "Expected data-chunk framing; got: " + wire);
    // No terminator written by ChunkedOutputStream itself.
    assertFalse(wire.contains("0\r\n"), "ChunkedOutputStream must not write the 0-chunk terminator; got: " + wire);
  }

  @Test
  public void close_is_idempotent() throws Exception {
    var sink = new ByteArrayOutputStream();
    var chunked = new ChunkedOutputStream(sink, new byte[16], new FastByteArrayOutputStream(256, 64));
    chunked.write("x".getBytes());
    chunked.close();
    // Second close must be a no-op (no exception, no extra bytes).
    int sizeAfterFirstClose = sink.size();
    chunked.close();
    assertEquals(sink.size(), sizeAfterFirstClose, "Second close must not write additional bytes");
  }

  @DataProvider
  public Object[][] writesAfterFailedFlush() {
    ThrowingConsumer<ChunkedOutputStream> single = chunked -> chunked.write('y');
    ThrowingConsumer<ChunkedOutputStream> array = chunked -> chunked.write("yz".getBytes(), 0, 2);
    return new Object[][]{
        {single, "1\r\ny\r\n"},
        {array, "2\r\nyz\r\n"}
    };
  }

  @Test(dataProvider = "writesAfterFailedFlush")
  public void write_after_failed_flush(ThrowingConsumer<ChunkedOutputStream> write, String nextChunk) throws Exception {
    // Use case: After the flush of a full buffer fails, a later write fails with the delegate's IOException again and
    // stores nothing. Once the delegate recovers, the buffered chunk is sent exactly once and writing carries on.
    var sink = new FailingOutputStream();
    var chunked = new ChunkedOutputStream(sink, new byte[4], new FastByteArrayOutputStream(256, 64));

    // Filling the buffer flushes it, and the delegate rejects the chunk.
    sink.failing = true;
    var e = expectThrows(IOException.class, () -> chunked.write("abcd".getBytes()));
    assertEquals(e.getMessage(), "The delegate failed.");

    // The buffer is still full, so the next write flushes again and fails the same way.
    e = expectThrows(IOException.class, () -> write.accept(chunked));
    assertEquals(e.getMessage(), "The delegate failed.");
    assertEquals(sink.size(), 0);

    // With a working delegate the same write sends the pending chunk once and buffers the new bytes.
    sink.failing = false;
    write.accept(chunked);
    chunked.close();
    assertEquals(sink.toString(StandardCharsets.US_ASCII), "4\r\nabcd\r\n" + nextChunk);
  }

  @FunctionalInterface
  public interface ThrowingConsumer<T> {
    void accept(T value) throws IOException;
  }

  private static class FailingOutputStream extends OutputStream {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private boolean failing;

    public int size() {
      return bytes.size();
    }

    public String toString(Charset charset) {
      return bytes.toString(charset);
    }

    @Override
    public void write(int b) throws IOException {
      write(new byte[]{(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      if (failing) {
        throw new IOException("The delegate failed.");
      }

      bytes.write(b, off, len);
    }
  }
}
