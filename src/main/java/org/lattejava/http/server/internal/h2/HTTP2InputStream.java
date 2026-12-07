/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal.h2;

import module java.base;

/**
 * Per-stream input. Backed by an ArrayBlockingQueue<byte[]> filled by the connection reader thread. Two zero-length
 * byte[] instances are sentinels: one for the end of the body (END_STREAM) and one for a stream that was reset before
 * its body ended. A read that reaches the reset sentinel throws {@link EOFException}, as a truncated HTTP/1.1 body
 * does, so a handler never takes a partial body for a complete one.
 *
 * @author Daniel DeGroff
 */
public class HTTP2InputStream extends InputStream {
  private static final byte[] EOF_SENTINEL = new byte[0];

  private static final byte[] RESET_SENTINEL = new byte[0];

  private final BlockingQueue<byte[]> queue;

  private byte[] current;
  private int currentPos;
  private boolean eof;
  private boolean reset;

  public HTTP2InputStream(BlockingQueue<byte[]> queue) {
    this.queue = queue;
  }

  public static byte[] eofSentinel() {
    return EOF_SENTINEL;
  }

  public static byte[] resetSentinel() {
    return RESET_SENTINEL;
  }

  @Override
  public int read() throws IOException {
    byte[] one = new byte[1];
    int n = read(one, 0, 1);
    return n == -1 ? -1 : one[0] & 0xFF;
  }

  @Override
  public int read(byte[] dst, int off, int len) throws IOException {
    if (reset) {
      throw resetException();
    }
    if (eof) return -1;
    if (current == null || currentPos >= current.length) {
      try {
        current = queue.take();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new InterruptedIOException();
      }
      currentPos = 0;
      if (current == RESET_SENTINEL) {
        reset = true;
        throw resetException();
      }
      if (current.length == 0) {
        eof = true;
        return -1;
      }
    }
    int copy = Math.min(len, current.length - currentPos);
    System.arraycopy(current, currentPos, dst, off, copy);
    currentPos += copy;
    return copy;
  }

  private static EOFException resetException() {
    return new EOFException("The HTTP/2 stream was reset before the end of the request body.");
  }
}
