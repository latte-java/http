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

public class PushbackInputStreamTest {
  @Test
  public void pushAfterBufferIsConsumed() throws IOException {
    // Use case: Once every pushed-back byte has been read, a new push is accepted and its bytes are read next.
    var stream = new PushbackInputStream(new ByteArrayInputStream(new byte[0]), null);
    stream.push(bytes("abc"), 0, 3);
    assertEquals(stream.readNBytes(3), bytes("abc"));
    assertEquals(stream.getAvailableBufferedBytesRemaining(), 0);

    stream.push(bytes("xyz"), 1, 2);
    assertEquals(stream.getAvailableBufferedBytesRemaining(), 2);
    assertEquals(stream.readNBytes(2), bytes("yz"));
  }

  @Test
  public void pushTwiceWithoutReading() {
    // Use case: Pushing bytes back while earlier pushed-back bytes are unread fails and leaves the first push intact.
    var stream = new PushbackInputStream(new ByteArrayInputStream(new byte[0]), null);
    stream.push(bytes("abc"), 0, 3);

    var e = expectThrows(IllegalStateException.class, () -> stream.push(bytes("xyz"), 0, 3));
    assertEquals(e.getMessage(), "You are not allowed to push more bytes back on to the InputStream until you have read the previously pushed bytes.");
    assertEquals(stream.getAvailableBufferedBytesRemaining(), 3);
  }

  @Test
  public void pushTwiceWithPartialRead() throws IOException {
    // Use case: Pushing bytes back while some earlier pushed-back bytes remain unread fails, and the remainder of the
    // first push is still read next.
    var stream = new PushbackInputStream(new ByteArrayInputStream(new byte[0]), null);
    stream.push(bytes("abc"), 0, 3);
    assertEquals(stream.read(), 'a');

    var e = expectThrows(IllegalStateException.class, () -> stream.push(bytes("xyz"), 0, 3));
    assertEquals(e.getMessage(), "You are not allowed to push more bytes back on to the InputStream until you have read the previously pushed bytes.");
    assertEquals(stream.readNBytes(2), bytes("bc"));
  }

  @Test
  public void readFromPushbackDoesNotReadDelegate() throws IOException {
    // Use case: A read served from pushed-back bytes returns only those bytes without touching the delegate, and only
    // delegate reads are counted by the instrumenter.
    var instrumenter = new CountingInstrumenter();
    var stream = new PushbackInputStream(new ByteArrayInputStream(bytes("delegate")), instrumenter);
    stream.push(bytes("ab"), 0, 2);

    // The pushed-back bytes come back alone even though the destination has room for more.
    byte[] buffer = new byte[16];
    assertEquals(stream.read(buffer, 0, buffer.length), 2);
    assertEquals(Arrays.copyOf(buffer, 2), bytes("ab"));
    assertEquals(instrumenter.getBytesRead(), 0);

    // The next read reaches the delegate and is counted.
    assertEquals(stream.read(buffer, 0, buffer.length), 8);
    assertEquals(Arrays.copyOf(buffer, 8), bytes("delegate"));
    assertEquals(instrumenter.getBytesRead(), 8);
  }

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }
}
