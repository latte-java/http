/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal.h2;

import module java.base;
import module org.lattejava.http;

/**
 * The request body of one stream: the bytes the connection's reader thread has received and the handler has not read
 * yet, and the stream's receive-side flow control (RFC 9113 §5.2, §6.9).
 * <p>
 * The reader thread appends and never waits. The stream's receive window bounds the bytes held here, because it is only
 * reopened as the handler reads: the bytes held, the credit not yet returned and the room left in the window always add
 * up to the stream's window.
 * <p>
 * The lock guards the buffer and the credit count. A WINDOW_UPDATE is queued with no lock held, because the wait for
 * room in the writer's queue must hold up nobody but this handler.
 *
 * @author Daniel DeGroff
 */
public class HTTP2InputStream extends InputStream {
  private static final int INITIAL_BUFFER_SIZE = 8 * 1024;

  private final int capacity;

  private final Condition changed;

  private final int creditThreshold;

  private final ReentrantLock lock = new ReentrantLock();

  private final HTTP2Window receiveWindow;

  private final int streamId;

  private final Throughput throughput;

  private final HTTP2WriterThread writer;

  private boolean aborted;

  // A ring: the unread bytes start at position and wrap around the end of the array.
  private byte[] buffer;

  private int count;

  private boolean ended;

  private volatile long lastReadInstant;

  // Window bytes the handler has read, or that were padding, and that have not been returned with a WINDOW_UPDATE yet.
  private int pendingCredit;

  private int position;

  public HTTP2InputStream(int streamId, HTTP2Window receiveWindow, int creditThreshold, Throughput throughput,
                          HTTP2WriterThread writer) {
    this.streamId = streamId;
    this.receiveWindow = receiveWindow;
    // The window must be as it was when the stream opened: the client can never have more outstanding than that.
    this.capacity = (int) receiveWindow.available();
    this.creditThreshold = creditThreshold;
    this.throughput = throughput;
    this.writer = writer;
    this.changed = lock.newCondition();
  }

  /**
   * Fails the handler's read of the body because the stream was reset, and drops the unread bytes. A body that ended
   * and was read to its end is left alone. May be called from any thread.
   */
  public void abort() {
    lock.lock();
    try {
      if (ended && count == 0) {
        return;
      }

      aborted = true;
      buffer = null;
      count = 0;
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /**
   * Adds a DATA frame the caller has already taken from the stream's receive window; {@code padding} is the rest of
   * its flow-controlled length. Never waits. Reader-thread-only.
   */
  public void append(byte[] data, int padding) {
    lock.lock();
    try {
      if (aborted || ended) {
        return;
      }

      if (data.length > 0) {
        ensureRoom(data.length);
        int tail = (int) (((long) position + count) % buffer.length);
        int first = Math.min(data.length, buffer.length - tail);
        System.arraycopy(data, 0, buffer, tail, first);
        System.arraycopy(data, first, buffer, 0, data.length - first);
        count += data.length;
      }

      // The handler's next read returns the padding's credit, since returning credit may wait on the writer.
      pendingCredit += padding;
      if (data.length > 0) {
        changed.signalAll();
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Marks the end of the body. Unread bytes stay readable, and no more credit is returned. Reader-thread-only.
   */
  public void end() {
    lock.lock();
    try {
      ended = true;
      if (count == 0) {
        buffer = null;
      }
      changed.signalAll();
    } finally {
      lock.unlock();
    }
  }

  /**
   * @return The instant the handler last read bytes of the body, or 0 if it has read none.
   */
  public long lastReadInstant() {
    return lastReadInstant;
  }

  @Override
  public int read() throws IOException {
    byte[] one = new byte[1];
    int n = read(one, 0, 1);
    return n == -1 ? -1 : one[0] & 0xFF;
  }

  @Override
  public int read(byte[] dst, int off, int len) throws IOException {
    Objects.checkFromIndexSize(off, len, dst.length);
    if (len == 0) {
      return 0;
    }

    int credit = 0;
    long creditNanos = 0;
    int read;
    lock.lock();
    try {
      while (!aborted && count == 0 && !ended) {
        changed.await();
      }

      if (aborted) {
        throw new EOFException("The HTTP/2 stream was reset before the end of the request body.");
      }

      if (count == 0) {
        return -1;
      }

      read = Math.min(len, count);
      int first = Math.min(read, buffer.length - position);
      System.arraycopy(buffer, position, dst, off, first);
      System.arraycopy(buffer, 0, dst, off + first, read - first);
      count -= read;
      position += first;
      if (count == 0) {
        position = 0;
        if (ended) {
          // Nothing more will be held here, and the response may go on for a long time.
          buffer = null;
        }
      } else if (position == buffer.length) {
        position = read - first;
      }

      pendingCredit += read;
      if (!ended && pendingCredit >= creditThreshold) {
        credit = pendingCredit;
        creditNanos = System.nanoTime();
        pendingCredit = 0;
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException();
    } finally {
      lock.unlock();
    }

    if (credit > 0) {
      returnCredit(credit, creditNanos);
    }

    lastReadInstant = System.currentTimeMillis();
    return read;
  }

  // The array grows with the bytes that are waiting, so a small body never costs a whole window of memory.
  private void ensureRoom(int length) {
    // In long arithmetic: a window may be close to the largest array there is, and these sums would overflow an int.
    long needed = (long) count + length;
    if (buffer != null && needed <= buffer.length) {
      return;
    }

    long doubled = buffer == null ? INITIAL_BUFFER_SIZE : (long) buffer.length * 2;
    byte[] grown = new byte[(int) Math.min(Math.max(doubled, needed), capacity)];
    if (count > 0) {
      int first = Math.min(count, buffer.length - position);
      System.arraycopy(buffer, position, grown, 0, first);
      System.arraycopy(buffer, 0, grown, first, count - first);
    }

    buffer = grown;
    position = 0;
  }

  // Called with no lock held. The body may end, or the stream be reset, before the frame is written: RFC 9113 §6.9 has
  // the client accept a WINDOW_UPDATE on such a stream. creditNanos was taken under the lock, when the credit was.
  private void returnCredit(int credit, long creditNanos) throws IOException {
    // The window reopens before the frame is queued, so the reader never sees data arrive against uncounted credit.
    receiveWindow.increment(credit);
    throughput.readUnblocked(creditNanos);
    if (!writer.enqueueOrCloseWriter(new HTTP2Frame.WindowUpdateFrame(streamId, credit))) {
      // The writer reports an interrupted wait the same way as a closed writer, with the thread's interrupt status set.
      if (Thread.currentThread().isInterrupted()) {
        throw new InterruptedIOException();
      }

      throw new IOException("Unable to return flow-control credit on HTTP/2 stream [" + streamId
          + "] because the connection's writer is closed.");
    }
  }
}
