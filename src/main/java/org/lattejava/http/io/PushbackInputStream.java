/*
 * Copyright (c) 2025, FusionAuth, All Rights Reserved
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
package org.lattejava.http.io;

import module java.base;
import module org.lattejava.http;

/**
 * An input stream that allows bytes that were read to be pushed back so that they are read again.
 * <p>
 * The stream keeps its own copy of the bytes pushed back, so the caller is free to reuse its buffer after a push. A push
 * is accepted at any time. Bytes pushed back while earlier pushed-back bytes are still unread are placed in front of
 * them, which keeps the stream in its original order when a reader returns the tail of what it just read.
 * <p>
 * This class is not thread safe.
 *
 * @author Daniel DeGroff
 */
public class PushbackInputStream extends InputStream {
  private final byte[] b1 = new byte[1];

  private final InputStream delegate;

  private final Instrumenter instrumenter;

  // Owned by this stream and never shared. Allocated on the first push and reused for the life of the stream. The
  // unread pushed-back bytes are those in [bufferPosition, bufferEndPosition).
  private byte[] buffer;

  private int bufferEndPosition;

  private int bufferPosition;

  public PushbackInputStream(InputStream delegate, Instrumenter instrumenter) {
    this.delegate = delegate;
    this.instrumenter = instrumenter;
  }

  public int getAvailableBufferedBytesRemaining() {
    return bufferEndPosition - bufferPosition;
  }

  /**
   * Push back bytes so that they are the next bytes read from this stream. The bytes are copied.
   *
   * @param bytes  the buffer that contains the bytes to push back.
   * @param offset the offset into the buffer of the first byte to push back.
   * @param length the number of bytes to push back.
   * @throws IndexOutOfBoundsException if the offset and length do not describe a range inside the buffer.
   */
  public void push(byte[] bytes, int offset, int length) {
    Objects.checkFromIndexSize(offset, length, bytes.length);
    if (length == 0) {
      return;
    }

    // Earlier reads freed enough room in front of the unread bytes, so the pushed bytes go there.
    int unread = bufferEndPosition - bufferPosition;
    if (unread > 0 && bufferPosition >= length) {
      bufferPosition -= length;
      System.arraycopy(bytes, offset, buffer, bufferPosition, length);
      return;
    }

    // Lay out the pushed bytes followed by the unread bytes from the start of the buffer, growing it when needed.
    int total = length + unread;
    byte[] target = buffer != null && buffer.length >= total ? buffer : new byte[total];
    if (unread > 0) {
      System.arraycopy(buffer, bufferPosition, target, length, unread);
    }

    System.arraycopy(bytes, offset, target, 0, length);
    buffer = target;
    bufferPosition = 0;
    bufferEndPosition = total;
  }

  @Override
  public int read(byte[] b, int off, int len) throws IOException {
    int available = bufferEndPosition - bufferPosition;
    if (available > 0) {
      int read = Math.min(len, available);
      System.arraycopy(buffer, bufferPosition, b, off, read);
      bufferPosition += read;

      // Note that we must return after reading from the buffer.
      // - We don't know if we are at the end of the InputStream. Calling read again will block causing us not to be able to
      //   complete processing of the bytes we just read from the buffer in order to send the HTTP response.
      //   The end result is the client will block while waiting for us to send a response until we take an exception waiting
      //   for the read timeout.
      // - Do not count this as a read from the client, that would double count.
      //   We should only be counting bytes read from the delegate.
      return read;
    }

    var read = delegate.read(b, off, len);
    if (read > 0 && instrumenter != null) {
      instrumenter.readFromClient(read);
    }

    return read;
  }

  @Override
  public int read() throws IOException {
    var read = read(b1);
    if (read <= 0) {
      return read;
    }

    return b1[0] & 0xFF;
  }
}
