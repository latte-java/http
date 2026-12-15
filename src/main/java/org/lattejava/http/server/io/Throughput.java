/*
 * Copyright (c) 2024-2025, FusionAuth, All Rights Reserved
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
package org.lattejava.http.server.io;

import org.lattejava.http.server.internal.h1.*;

/**
 * This class allows the {@link HTTP1Connection} to hook into other classes without
 * passing around interfaces, loggers, and configuration.
 *
 * @author Brian Pontarelli
 */
public class Throughput {
  private final long readThroughputDelay;

  private final long writeThroughputDelay;

  private long firstReadInstant;

  // Set once the client has been given room to send, which makes readUnblockedNanos meaningful.
  private volatile boolean hasReadUnblocked;

  private long lastReadInstant;

  private long lastWroteInstant;

  private long numberOfBytesRead;

  private long numberOfBytesWritten;

  // Set and read by the thread that reads from the client.
  private boolean readBlocked;

  private long readBlockedNanos;

  private volatile boolean readInProgress;

  // The instant the client was last given room to send.
  private volatile long readUnblockedNanos;

  private long readWaitNanos;

  // The instant the wait in progress began, or the write epoch if that began later.
  private long writeStartNanos;

  private long writeWaitNanos;

  private int writesInProgress;

  public Throughput(long readThroughputDelay, long writeThroughputDelay) {
    this.readThroughputDelay = readThroughputDelay;
    this.writeThroughputDelay = writeThroughputDelay;
  }

  public synchronized long lastUsed() {
    if (lastReadInstant == 0 && lastWroteInstant == 0) {
      return Long.MAX_VALUE;
    }

    return Math.max(lastReadInstant, lastWroteInstant);
  }

  /**
   * @return The instant of the last write, or 0 if nothing has been written this epoch.
   */
  public synchronized long lastWroteInstant() {
    return lastWroteInstant;
  }

  /**
   * Says whether the client has room to send the bytes the next read waits for. A protocol with flow control calls
   * this before a read that waits for the client's next bytes, from the thread that makes the read.
   * <p>
   * A client with no room can only send once it is given some, so that read's wait counts against the client from
   * {@link #readUnblocked(long)} on, and not at all if no room is given before the read returns. This covers one read:
   * once the client has started to send something, it owes the rest of it.
   *
   * @param blocked True when the client has nothing it is allowed to send.
   */
  public void readBlocked(boolean blocked) {
    readBlocked = blocked;
    if (blocked) {
      readBlockedNanos = System.nanoTime();
    }
  }

  /**
   * Signals that a read from the client has returned.
   *
   * @param numberOfBytes  The number of bytes read, or a negative number when the read hit the end of the stream or
   *                       failed. Nothing is recorded for a negative number.
   * @param readStartNanos The value {@link #readStarted()} returned for this read.
   */
  public void readFinished(long numberOfBytes, long readStartNanos) {
    // Take the end of the read before the lock, in a synchronized block rather than a synchronized method, so that time
    // spent waiting for the lock is not counted as time spent waiting on the client.
    long readEndNanos = System.nanoTime();
    synchronized (this) {
      readInProgress = false;
      if (numberOfBytes < 0) {
        return;
      }

      // Time before the client was last given room to send is the server's, not the client's.
      boolean unblocked = hasReadUnblocked;
      long unblockedNanos = readUnblockedNanos;
      long waitStartNanos = unblocked && unblockedNanos - readStartNanos > 0 ? unblockedNanos : readStartNanos;
      boolean stillBlocked = readBlocked && !(unblocked && unblockedNanos - readBlockedNanos > 0);
      readBlocked = false;

      long now = System.currentTimeMillis();
      if (firstReadInstant == 0) {
        // The clock starts at the first byte of the epoch, so the wait for that byte does not count.
        firstReadInstant = now;
      } else if (!stillBlocked) {
        readWaitNanos += Math.max(0, readEndNanos - waitStartNanos);
      }

      numberOfBytesRead += numberOfBytes;
      lastReadInstant = now;
    }
  }

  /**
   * @return True while a read is waiting on the client. Safe to call from another thread.
   */
  public boolean readInProgress() {
    return readInProgress;
  }

  /**
   * Signals that a read from the client is about to start.
   *
   * @return The instant the read started, to pass to {@link #readFinished(long, long)}.
   */
  public long readStarted() {
    readInProgress = true;
    return System.nanoTime();
  }

  /**
   * The read throughput of the current epoch: the bytes read divided by the time spent waiting on the client for them.
   * The time the server spends between reads, such as a handler working on what it has read so far, does not count
   * against the client.
   *
   * @param now The current instant.
   * @return The bytes per second, or {@link Long#MAX_VALUE} when there is nothing to measure yet or the read delay has
   *     not passed since the first byte of the epoch.
   */
  public synchronized long readThroughput(long now) {
    // Haven't read anything yet, or we read everything without waiting after the first byte.
    if (firstReadInstant == 0 || numberOfBytesRead == 0 || readWaitNanos <= 0) {
      return Long.MAX_VALUE;
    }

    // We are within the read delay and do not yet have enough data to make a meaningful calculation for actual throughput.
    if (now - firstReadInstant < readThroughputDelay) {
      return Long.MAX_VALUE;
    }

    // Only read data counts: whether anything has been written has no bearing on how fast the client is sending.
    double result = ((double) numberOfBytesRead / (double) readWaitNanos) * 1_000_000_000;
    return Math.round(result);
  }

  /**
   * Signals that the client was given room to send, such as flow-control credit. May be called from any thread.
   *
   * @param nanos The {@link System#nanoTime()} at which the room was given.
   */
  public void readUnblocked(long nanos) {
    readUnblockedNanos = nanos;
    hasReadUnblocked = true;
  }

  /**
   * Starts a fresh read-side measurement epoch. Called when a connection enters a read phase so the throughput sample
   * measures the current phase rather than the connection's lifetime (an idle gap would otherwise poison the
   * denominator and evict a healthy client). The instant of the last read is kept, since it records activity on the
   * connection and is not part of the measurement.
   */
  public synchronized void resetRead() {
    firstReadInstant = 0;
    numberOfBytesRead = 0;
    readWaitNanos = 0;
  }

  /**
   * Starts a fresh write-side measurement epoch. Called when a connection begins writing a response. A wait that is in
   * progress is measured from here.
   */
  public synchronized void resetWrite() {
    lastWroteInstant = 0;
    numberOfBytesWritten = 0;
    writeStartNanos = System.nanoTime();
    writeWaitNanos = 0;
  }

  /**
   * Ends a wait that {@link #writeStarted()} began, whether or not the write succeeded.
   */
  public synchronized void writeFinished() {
    if (--writesInProgress == 0) {
      writeWaitNanos += System.nanoTime() - writeStartNanos;
    }
  }

  /**
   * Signals that the server has bytes for the client and is about to wait on the client to take them: a write to the
   * socket, or a wait for the flow-control credit to send them. Waits may overlap, on any threads. Time during which
   * several of them wait is counted once.
   */
  public synchronized void writeStarted() {
    if (writesInProgress++ == 0) {
      writeStartNanos = System.nanoTime();
    }
  }

  /**
   * The write throughput of the current epoch: the bytes written divided by the time spent waiting on the client to
   * take them, including a wait that is still in progress. The time the server spends between writes, such as a handler
   * working on the rest of its response, does not count against the client.
   *
   * @return The bytes per second, or {@link Long#MAX_VALUE} until the time spent waiting on the client in this epoch
   *     reaches the write delay.
   */
  public synchronized long writeThroughput() {
    long waitNanos = writeWaitNanos;
    if (writesInProgress > 0) {
      waitNanos += System.nanoTime() - writeStartNanos;
    }

    // Nothing has waited on the client, or not for long enough to make a meaningful calculation for actual throughput.
    if (waitNanos <= 0 || waitNanos < writeThroughputDelay * 1_000_000) {
      return Long.MAX_VALUE;
    }

    double result = ((double) numberOfBytesWritten / (double) waitNanos) * 1_000_000_000;
    return Math.round(result);
  }

  /**
   * Signals that some number of bytes were wrote to a client.
   *
   * @param numberOfBytes The number of bytes.
   */
  public synchronized void wrote(long numberOfBytes) {
    numberOfBytesWritten += numberOfBytes;
    lastWroteInstant = System.currentTimeMillis();
  }
}
