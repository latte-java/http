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

  private long firstWroteInstant;

  private long lastReadInstant;

  private long lastReadNanos;

  private long lastWroteInstant;

  private long numberOfBytesRead;

  private long numberOfBytesWritten;

  private volatile boolean readInProgress;

  private long readWaitNanos;

  private boolean timeBetweenReadsCounts;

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
   * Signals that a read from the client has returned.
   *
   * @param numberOfBytes  The number of bytes read, or a negative number when the read hit the end of the stream or
   *                       failed. Nothing is recorded for a negative number.
   * @param readStartNanos The value {@link #readStarted()} returned for this read.
   */
  public synchronized void readFinished(long numberOfBytes, long readStartNanos) {
    readInProgress = false;
    if (numberOfBytes < 0) {
      return;
    }

    long now = System.currentTimeMillis();
    long nowNanos = System.nanoTime();
    if (firstReadInstant == 0) {
      // The clock starts at the first byte of the epoch, so the wait for that byte does not count.
      firstReadInstant = now;
    } else {
      readWaitNanos += nowNanos - (timeBetweenReadsCounts ? lastReadNanos : readStartNanos);
    }

    numberOfBytesRead += numberOfBytes;
    lastReadInstant = now;
    lastReadNanos = nowNanos;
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
   * against the client unless {@link #timeBetweenReadsCounts()} was called.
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
   * Counts all the time from the first read of an epoch to the last as time spent waiting on the client, including the
   * time between reads. For a connection whose reads are not driven by a handler, such as HTTP/2, where a single thread
   * reads frames for every stream.
   */
  public synchronized void timeBetweenReadsCounts() {
    timeBetweenReadsCounts = true;
  }

  /**
   * Starts a fresh write-side measurement epoch. Called when a connection begins writing a response.
   */
  public synchronized void resetWrite() {
    firstWroteInstant = 0;
    lastWroteInstant = 0;
    numberOfBytesWritten = 0;
  }

  public synchronized long writeThroughput(long now) {
    // Haven't written anything yet or not enough time has passed to calculated throughput (2s)
    if (firstWroteInstant == 0 || numberOfBytesWritten == 0) {
      return Long.MAX_VALUE;
    }

    // Always use currentTime since this calculation is ongoing until the client reads all the bytes
    long millis = now - firstWroteInstant;
    if (millis < writeThroughputDelay) {
      return Long.MAX_VALUE;
    }

    double result = ((double) numberOfBytesWritten / (double) millis) * 1_000;
    return Math.round(result);
  }

  /**
   * Signals that some number of bytes were wrote to a client.
   *
   * @param numberOfBytes The number of bytes.
   */
  public synchronized void wrote(long numberOfBytes) {
    long now = System.currentTimeMillis();
    if (firstWroteInstant == 0) {
      firstWroteInstant = now;
    }

    numberOfBytesWritten += numberOfBytes;
    lastWroteInstant = now;
  }
}
