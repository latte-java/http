/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.io;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.io.PushbackInputStream;

import static org.testng.Assert.*;

public class FixedLengthInputStreamTest {
  @DataProvider(name = "largeContentLengths")
  public Object[][] largeContentLengths() {
    long twoToThe31 = 1L << 31;
    long twoToThe32 = 1L << 32;

    List<Object[]> rows = new ArrayList<>();
    for (int length : new int[]{1, 2048, 65536}) {
      for (long contentLength : new long[]{
          Integer.MAX_VALUE,
          twoToThe31,
          twoToThe31 + length,
          twoToThe31 + length + 1,
          twoToThe32 - 1,
          twoToThe32,
          twoToThe32 + 1,
          twoToThe32 + length,
          twoToThe32 * 2,
          Long.MAX_VALUE
      }) {
        rows.add(new Object[]{contentLength, length});
      }
    }

    return rows.toArray(new Object[0][]);
  }

  @Test
  public void read_bodyShorterThanBuffer_doesNotAliasTheCallersBuffer() throws IOException {
    // Use case: A read that asks for more than the body returns only the body, and the next request is still read
    // intact from the delegate after the caller overwrites its buffer.
    byte[] body = bytes("These pretzels are making me thirsty.");
    byte[] nextRequest = bytes("GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\n\r\n");
    var pushback = new PushbackInputStream(new ByteArrayInputStream(concat(body, nextRequest)), null);
    var stream = new FixedLengthInputStream(pushback, body.length);

    // Ask for more than the body and the next request combined.
    byte[] buffer = new byte[body.length + nextRequest.length + 100];
    int read = stream.read(buffer, 0, buffer.length);
    assertEquals(read, body.length);
    assertEquals(Arrays.copyOf(buffer, read), body);

    // Nothing past the body reached the caller's buffer or was pushed back.
    assertEquals(Arrays.copyOfRange(buffer, read, buffer.length), new byte[buffer.length - read]);
    assertEquals(pushback.getAvailableBufferedBytesRemaining(), 0);
    assertEquals(stream.read(buffer, 0, buffer.length), -1);

    // The caller reuses its buffer before the next request is read.
    Arrays.fill(buffer, (byte) 'Z');
    assertEquals(pushback.readAllBytes(), nextRequest);
  }

  @Test(dataProvider = "smallBodies")
  public void read_endsAtContentLength(int contentLength, int readSize) throws IOException {
    // Use case: Reading a body in pieces returns exactly Content-Length bytes and then reports the end of the stream,
    // leaving the bytes that follow the body in the delegate.
    byte[] body = bytes("0123456789".substring(0, contentLength));
    byte[] nextRequest = bytes("GET / HTTP/1.1\r\n");
    var pushback = new PushbackInputStream(new ByteArrayInputStream(concat(body, nextRequest)), null);
    var stream = new FixedLengthInputStream(pushback, contentLength);

    // Read until the end of the stream. The body can't take more reads than it has bytes.
    var actual = new ByteArrayOutputStream();
    byte[] buffer = new byte[readSize];
    int read = 0;
    for (int i = 0; i <= contentLength && (read = stream.read(buffer, 0, readSize)) != -1; i++) {
      assertTrue(read > 0 && read <= readSize, "Unexpected read length [" + read + "]");
      actual.write(buffer, 0, read);
    }

    // The body is complete and every later read reports the end of the stream.
    assertEquals(read, -1);
    assertEquals(actual.toByteArray(), body);
    assertEquals(stream.read(buffer, 0, readSize), -1);
    assertEquals(stream.read(), -1);

    // The bytes after the body were not consumed or pushed back.
    assertEquals(pushback.getAvailableBufferedBytesRemaining(), 0);
    assertEquals(pushback.readAllBytes(), nextRequest);
  }

  @Test(dataProvider = "largeContentLengths")
  public void read_largeContentLength(long contentLength, int length) throws IOException {
    // Use case: With a Content-Length at or past the int boundaries, each read returns every byte asked for and nothing
    // is pushed back.
    var pushback = new PushbackInputStream(new FillingInputStream(), null);
    var stream = new FixedLengthInputStream(pushback, contentLength);
    byte[] buffer = new byte[length];
    byte[] expected = new byte[length];
    Arrays.fill(expected, (byte) 'X');

    // A fixed number of reads, so a read that makes no progress fails the test instead of hanging it.
    for (int i = 0; i < 3; i++) {
      Arrays.fill(buffer, (byte) 0);
      assertEquals(stream.read(buffer, 0, length), length);
      assertEquals(buffer, expected);
      assertEquals(pushback.getAvailableBufferedBytesRemaining(), 0);
    }
  }

  @Test
  public void read_pushedBackBytesLargerThanTheRead() throws IOException {
    // Use case: When the bytes pushed back ahead of a fixed length body hold the whole body and more of the next
    // request than one read asks for, the read returns only the body and the next request is still read intact.
    byte[] body = bytes("These pretzels are making me thirsty.");
    byte[] nextRequest = bytes("GET / HTTP/1.1\r\nHost: cyberdyne-systems.com\r\nX-Padding: " + "a".repeat(200) + "\r\n\r\n");

    // The preamble parser pushes back everything it read past the headers.
    byte[] leftOver = concat(body, nextRequest);
    var pushback = new PushbackInputStream(new ByteArrayInputStream(new byte[0]), null);
    pushback.push(leftOver, 0, leftOver.length);
    var stream = new FixedLengthInputStream(pushback, body.length);

    // Ask for more than the body but less than what was pushed back.
    byte[] buffer = new byte[body.length + 10];
    int read = stream.read(buffer, 0, buffer.length);
    assertEquals(read, body.length);
    assertEquals(Arrays.copyOf(buffer, read), body);
    assertEquals(stream.read(buffer, 0, buffer.length), -1);

    // Every byte of the next request is still there.
    assertEquals(pushback.getAvailableBufferedBytesRemaining(), nextRequest.length);
    assertEquals(pushback.readNBytes(nextRequest.length), nextRequest);
  }

  @Test
  public void read_singleByte() throws IOException {
    // Use case: Single byte reads return each byte of the body as an unsigned value and then the end of the stream,
    // without consuming the byte that follows the body.
    byte[] source = {0, 'a', (byte) 0xFF, 'N'};
    var pushback = new PushbackInputStream(new ByteArrayInputStream(source), null);
    var stream = new FixedLengthInputStream(pushback, 3);

    assertEquals(stream.read(), 0);
    assertEquals(stream.read(), 'a');
    assertEquals(stream.read(), 0xFF);
    assertEquals(stream.read(), -1);
    assertEquals(pushback.read(), 'N');
  }

  @Test
  public void read_zeroLength() throws IOException {
    // Use case: A read of no bytes returns zero without consuming the body while bytes remain, and reports the end of
    // the stream once the body is consumed.
    byte[] body = bytes("abc");
    var pushback = new PushbackInputStream(new ByteArrayInputStream(concat(body, bytes("next"))), null);
    var stream = new FixedLengthInputStream(pushback, body.length);
    byte[] buffer = new byte[8];

    // A read of no bytes before and partway through the body.
    assertEquals(stream.read(buffer, 0, 0), 0);
    assertEquals(stream.read(), 'a');
    assertEquals(stream.read(buffer, 0, 0), 0);
    assertEquals(buffer, new byte[8]);

    // The rest of the body is still there.
    assertEquals(stream.read(buffer, 0, buffer.length), 2);
    assertEquals(Arrays.copyOf(buffer, 2), bytes("bc"));

    // At the end of the body a read of no bytes reports the end of the stream.
    assertEquals(stream.read(buffer, 0, 0), -1);
  }

  @DataProvider(name = "smallBodies")
  public Object[][] smallBodies() {
    return new Object[][]{
        {0, 1},     // No body
        {0, 16},    // No body, larger read
        {1, 1},     // Shortest body
        {1, 2},     // Read one past the body
        {10, 1},    // One byte at a time
        {10, 3},    // Last read is partial
        {10, 5},    // Reads divide the body evenly
        {10, 9},    // Read one short of the body
        {10, 10},   // Read exactly the body
        {10, 11},   // Read one past the body
        {10, 100}   // Read far past the body
    };
  }

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] concat(byte[] first, byte[] second) {
    byte[] result = Arrays.copyOf(first, first.length + second.length);
    System.arraycopy(second, 0, result, first.length, second.length);
    return result;
  }

  /**
   * A source that never ends and always returns every byte asked for.
   */
  private static class FillingInputStream extends InputStream {
    @Override
    public int read() {
      return 'X';
    }

    @Override
    public int read(byte[] b, int off, int len) {
      Arrays.fill(b, off, off + len, (byte) 'X');
      return len;
    }
  }
}
