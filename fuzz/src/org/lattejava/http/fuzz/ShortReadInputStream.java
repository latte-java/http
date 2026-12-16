/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

/**
 * Serves a byte array a fixed number of bytes per read, the way a socket hands over a request that arrives in several
 * segments. Harnesses parse the same input from one read and from short reads to check that a parser's result does not
 * depend on where the reads split.
 */
public class ShortReadInputStream extends InputStream {
  private final byte[] data;
  private final int readSize;
  private int index;

  public ShortReadInputStream(byte[] data, int readSize) {
    this.data = data;
    this.readSize = Math.max(1, readSize);
  }

  @Override
  public int read() {
    return index < data.length ? data[index++] & 0xFF : -1;
  }

  @Override
  public int read(byte[] b, int off, int len) {
    if (len == 0) {
      return 0;
    }

    if (index >= data.length) {
      return -1;
    }

    int read = Math.min(Math.min(len, readSize), data.length - index);
    System.arraycopy(data, index, b, off, read);
    index += read;
    return read;
  }
}
