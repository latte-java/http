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

/**
 * A filter InputStream that reads a fixed length body. It never reads past the end of the body, so it works with any
 * delegate and leaves the bytes that follow the body unread. An {@link EOFException} is thrown if the delegate ends
 * before the full body has been read.
 *
 * @author Daniel DeGroff
 */
public class FixedLengthInputStream extends InputStream {
  private final byte[] b1 = new byte[1];

  private final InputStream delegate;

  private long bytesRemaining;

  public FixedLengthInputStream(InputStream delegate, long contentLength) {
    this.delegate = delegate;
    this.bytesRemaining = contentLength;
  }

  @Override
  public int read(byte[] b, int off, int len) throws IOException {
    if (bytesRemaining <= 0) {
      return -1;
    }

    // Never read past the end of the body. Bytes that follow it belong to the next request and stay in the delegate.
    int read = delegate.read(b, off, (int) Math.min(len, bytesRemaining));
    if (read < 0) {
      // RFC 9112 §8: a message that ends before Content-Length bytes arrive is incomplete, not a shorter body.
      throw new EOFException("Unexpected end of stream with [" + bytesRemaining + "] bytes of the fixed length body remaining.");
    }

    if (read > 0) {
      bytesRemaining -= read;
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
