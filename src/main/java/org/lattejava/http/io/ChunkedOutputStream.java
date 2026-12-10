/*
 * Copyright (c) 2022-2023, FusionAuth, All Rights Reserved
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
 * An OutputStream that writes back a chunked response.
 *
 * @author Brian Pontarelli
 */
public class ChunkedOutputStream extends OutputStream {
  private final byte[] buffer;
  private final FastByteArrayOutputStream chunkOutputStream;
  private final OutputStream delegate;
  private int bufferIndex;
  private boolean closed;

  public ChunkedOutputStream(OutputStream delegate, byte[] buffer, FastByteArrayOutputStream chuckOutputStream) {
    this.delegate = delegate;
    this.buffer = buffer;
    this.chunkOutputStream = chuckOutputStream;
  }

  /**
   * Flushes the final buffered data chunk. Does NOT write the last-chunk marker, trailers, or the terminating CRLF, and
   * does NOT close the delegate — the owning {@code HTTP1OutputProtocol.commitTrailers()} writes the chunk terminator
   * (and any trailers) and flushes the socket sink.
   */
  @Override
  public void close() throws IOException {
    if (!closed) {
      flush();
    }
    closed = true;
  }

  @Override
  public void flush() throws IOException {
    if (closed) {
      return;
    }

    if (bufferIndex > 0) {
      // A flush that failed part way leaves its chunk behind. Discard it so the chunk isn't sent twice.
      chunkOutputStream.reset();
      chunkOutputStream.write(Integer.toHexString(bufferIndex).getBytes(StandardCharsets.US_ASCII));
      chunkOutputStream.write(HTTPValues.ControlBytes.CRLF);
      chunkOutputStream.write(buffer, 0, bufferIndex);
      chunkOutputStream.write(HTTPValues.ControlBytes.CRLF);
      delegate.write(chunkOutputStream.bytes(), 0, chunkOutputStream.size());
      chunkOutputStream.reset();
      bufferIndex = 0;
    }

    delegate.flush();
  }

  @Override
  public void write(byte[] b) throws IOException {
    write(b, 0, b.length);
  }

  @Override
  public void write(byte[] b, int offset, int length) throws IOException {
    // The last chunk has been sent, so nothing written from here on can reach the client. Discard it, as a response
    // with a Content-Length does. flush() stops emptying the buffer once closed, so buffering would never end.
    if (closed) {
      return;
    }

    int index = offset;
    int end = offset + length;
    while (index < end) {
      int wrote = Math.min(buffer.length - bufferIndex, end - index);
      System.arraycopy(b, index, buffer, bufferIndex, wrote);
      bufferIndex += wrote;
      index += wrote;

      if (bufferIndex >= buffer.length) {
        flush();
      }
    }
  }

  @Override
  public void write(int b) throws IOException {
    if (closed) {
      return;
    }

    // The buffer is only full here when the flush that should have emptied it failed. Flush again so this write fails
    // the same way, or empties the buffer if the delegate has recovered.
    if (bufferIndex >= buffer.length) {
      flush();
    }

    buffer[bufferIndex++] = (byte) b;
    if (bufferIndex >= buffer.length) {
      flush();
    }
  }
}
