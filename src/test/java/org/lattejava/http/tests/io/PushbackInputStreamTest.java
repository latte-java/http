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
  public void pushCopiesTheBytes() throws IOException {
    // Use case: The stream keeps its own copy of pushed-back bytes, so the caller overwriting its buffer after the push
    // does not change what is read back.
    var stream = new PushbackInputStream(new ByteArrayInputStream(new byte[0]), null);
    byte[] source = bytes("--abc--");
    stream.push(source, 2, 3);

    // The caller reuses its buffer before the pushed-back bytes are read.
    Arrays.fill(source, (byte) 'Z');
    assertEquals(stream.readNBytes(3), bytes("abc"));
  }

  @Test
  public void pushLargerThanAnEarlierPush() throws IOException {
    // Use case: A push that is larger than the room freed by earlier reads still lands in front of the unread bytes,
    // and the delegate is read once the pushed-back bytes are gone.
    var stream = new PushbackInputStream(new ByteArrayInputStream(bytes("delegate")), null);
    stream.push(bytes("abcd"), 0, 4);
    assertEquals(stream.read(), 'a');

    // Three bytes are unread and one byte of room is free in front of them.
    stream.push(bytes("0123456789"), 0, 10);
    assertEquals(stream.getAvailableBufferedBytesRemaining(), 13);
    assertEquals(stream.readNBytes(13), bytes("0123456789bcd"));

    assertEquals(stream.getAvailableBufferedBytesRemaining(), 0);
    assertEquals(stream.readNBytes(8), bytes("delegate"));
  }

  @Test
  public void pushOutOfRange() throws IOException {
    // Use case: A push whose offset and length run outside the source buffer is rejected and changes nothing, while a
    // push that ends exactly at the end of the source buffer is accepted.
    var stream = new PushbackInputStream(new ByteArrayInputStream(new byte[0]), null);
    byte[] source = bytes("abcdef");

    // One past the end, a negative offset, and a negative length.
    expectThrows(IndexOutOfBoundsException.class, () -> stream.push(source, 4, 3));
    expectThrows(IndexOutOfBoundsException.class, () -> stream.push(source, -1, 2));
    expectThrows(IndexOutOfBoundsException.class, () -> stream.push(source, 0, -1));
    assertEquals(stream.getAvailableBufferedBytesRemaining(), 0);

    // Exactly at the end.
    stream.push(source, 4, 2);
    assertEquals(stream.readNBytes(2), bytes("ef"));
  }

  @Test
  public void pushWhileBytesArePartlyRead() throws IOException {
    // Use case: A reader that takes part of the pushed-back bytes and returns the tail of what it took leaves the
    // stream in its original order from that point on.
    var stream = new PushbackInputStream(new ByteArrayInputStream(new byte[0]), null);
    stream.push(bytes("abcdef"), 0, 6);

    // Read four bytes and return the last two.
    byte[] taken = stream.readNBytes(4);
    assertEquals(taken, bytes("abcd"));
    stream.push(taken, 2, 2);

    assertEquals(stream.getAvailableBufferedBytesRemaining(), 4);
    assertEquals(stream.readNBytes(4), bytes("cdef"));
  }

  @Test
  public void pushWhileBytesAreUnread() throws IOException {
    // Use case: Pushing bytes back while none of the earlier pushed-back bytes have been read puts the new bytes in
    // front of them.
    var stream = new PushbackInputStream(new ByteArrayInputStream(new byte[0]), null);
    stream.push(bytes("abc"), 0, 3);
    stream.push(bytes("xyz"), 0, 3);

    assertEquals(stream.getAvailableBufferedBytesRemaining(), 6);
    assertEquals(stream.readNBytes(6), bytes("xyzabc"));
    assertEquals(stream.getAvailableBufferedBytesRemaining(), 0);
  }

  @Test
  public void pushZeroLength() throws IOException {
    // Use case: A push of no bytes changes nothing, with or without unread pushed-back bytes.
    var stream = new PushbackInputStream(new ByteArrayInputStream(bytes("delegate")), null);
    stream.push(bytes("abc"), 3, 0);
    assertEquals(stream.getAvailableBufferedBytesRemaining(), 0);

    stream.push(bytes("abc"), 0, 3);
    stream.push(bytes("xyz"), 0, 0);
    assertEquals(stream.getAvailableBufferedBytesRemaining(), 3);
    assertEquals(stream.readNBytes(11), bytes("abcdelegate"));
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
