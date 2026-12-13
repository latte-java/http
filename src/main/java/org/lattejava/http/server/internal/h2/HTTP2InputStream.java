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
 * The reader thread adds the data of each DATA frame and never waits. The stream's receive window is what bounds the
 * bytes held here: the window is only reopened as the handler reads, so a handler that is not reading stops its own
 * client once a window's worth is waiting, and holds up nothing else on the connection. At every instant the bytes held
 * here, the credit not yet returned and the room left in the window add up to the stream's window.
 * <p>
 * The handler's read returns credit with a WINDOW_UPDATE once enough has been read. The frame is queued with no lock
 * held, because the writer's queue may be full and the wait for room in it must hold up nobody but this handler.
 * <p>
 * A lock and a condition are used instead of a monitor so that a handler's virtual thread waiting for the body does not
 * pin its carrier thread.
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

  // Bytes the client has spent from the stream's window that the handler has read, or that were padding, and that have
  // not been returned with a WINDOW_UPDATE yet.
  private int pendingCredit;

  private int position;

  /**
   * @param streamId        The stream this is the request body of.
   * @param receiveWindow   The stream's receive window. It must be as it was when the stream opened: the client can
   *                        never have more than that outstanding, so it is the most this holds.
   * @param creditThreshold The amount of unreturned credit at which a WINDOW_UPDATE is sent.
   * @param throughput      The connection's throughput, which is told when the client is given room to send.
   * @param writer          The connection's writer.
   */
  public HTTP2InputStream(int streamId, HTTP2Window receiveWindow, int creditThreshold, Throughput throughput,
                          HTTP2WriterThread writer) {
    this.streamId = streamId;
    this.receiveWindow = receiveWindow;
    this.capacity = (int) receiveWindow.available();
    this.creditThreshold = creditThreshold;
    this.throughput = throughput;
    this.writer = writer;
    this.changed = lock.newCondition();
  }

  /**
   * Fails the handler's read of the body because the stream was reset before the handler read all of it, and drops the
   * bytes it has not read. A body that ended and was read to its end is left alone, so the handler still sees its end.
   * No credit is returned from here on. May be called from any thread.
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
   * Adds a DATA frame the client was allowed to send, which the caller has already taken from the stream's receive
   * window. Never waits. Called from the connection's reader thread.
   *
   * @param data    The data of the frame.
   * @param padding The rest of the frame's flow-controlled length: its padding, which the handler never reads, so its
   *                credit is owed as soon as it arrives.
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

      // The handler returns the padding's credit as well, since returning credit may wait on the writer. A handler
      // waiting on an empty body is woken to do it, or padding alone could spend the whole window.
      pendingCredit += padding;
      if (data.length > 0 || pendingCredit >= creditThreshold) {
        changed.signalAll();
      }
    } finally {
      lock.unlock();
    }
  }

  /**
   * Marks the end of the body. The bytes the handler has not read yet stay readable, and no more credit is returned,
   * since the client has nothing left to send. Called from the connection's reader thread.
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

    // The loop is for a handler woken only to return the credit for padding: it has nothing to hand back, so it returns
    // the credit and waits again.
    while (true) {
      int credit = 0;
      long creditNanos = 0;
      int read = 0;
      lock.lock();
      try {
        // The threshold is part of what a read waits for: the credit for padding arrives while the handler waits for
        // data.
        while (!aborted && count == 0 && !ended && pendingCredit < creditThreshold) {
          changed.await();
        }

        if (aborted) {
          throw new EOFException("The HTTP/2 stream was reset before the end of the request body.");
        }

        if (count > 0) {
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
        } else if (ended) {
          return -1;
        }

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

      if (read > 0) {
        lastReadInstant = System.currentTimeMillis();
        return read;
      }
    }
  }

  /**
   * Makes room for {@code length} more bytes. The array starts small and grows with the bytes that are waiting, up to
   * the stream's window, so a small body, or a handler that keeps up, never costs a whole window of memory.
   */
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

  /**
   * Reopens the stream's receive window by {@code credit} and tells the client. Called with no lock held.
   * <p>
   * The body may end, or the stream may be reset, between the handler taking the credit and this frame being written.
   * RFC 9113 §6.9 has the client accept a WINDOW_UPDATE on a stream it has just ended or that was just reset, so that
   * is harmless.
   *
   * @param credit      The credit to return.
   * @param creditNanos The instant the credit was taken, under the lock, so it is before anything that ends this body.
   */
  private void returnCredit(int credit, long creditNanos) throws IOException {
    // The window reopens before the frame is queued, so the reader thread never sees data arrive against credit it has
    // not counted.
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
