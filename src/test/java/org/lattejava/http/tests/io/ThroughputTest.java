/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.io;

import module java.base;
import module org.testng;

import org.lattejava.http.server.io.Throughput;
import org.lattejava.http.server.io.ThroughputInputStream;
import org.lattejava.http.server.io.ThroughputOutputStream;

import static org.testng.Assert.*;

public class ThroughputTest {
  @Test
  public void readBlocked_coversOneRead() {
    // Use case: A read that began while the client had no room to send is not charged to the client. The reads after
    // it are, since a client that has started to send owes the rest.
    var t = new Throughput(0, 0);
    read(t, 1_000, 0);

    t.readBlocked(true);
    read(t, 1_000, 60_000);
    assertEquals(t.readThroughput(System.currentTimeMillis()), Long.MAX_VALUE);

    read(t, 1_000, 1_000);
    long rate = t.readThroughput(System.currentTimeMillis());
    assertTrue(rate > 2_500 && rate <= 3_000, "Expected only the second wait to count, got [" + rate + "]");
  }

  @Test
  public void readBlocked_waitCountsFromWhenRoomIsGiven() throws Exception {
    // Use case: A client with no room to send is given room while a read waits on it. The client is charged for the
    // time it took from then on, not for the time it could not send.
    var t = new Throughput(0, 0);
    read(t, 1_000, 0);

    t.readBlocked(true);
    long start = System.nanoTime() - TimeUnit.SECONDS.toNanos(60);
    t.readUnblocked(System.nanoTime());
    Thread.sleep(100);
    t.readFinished(1_000, start);

    // Two thousand bytes over the hundred milliseconds or so since the room was given.
    long rate = t.readThroughput(System.currentTimeMillis());
    assertTrue(rate > 2_000 && rate <= 20_000, "Expected the wait since the room was given, got [" + rate + "]");
  }

  @Test
  public void readFinished_endOfStreamRecordsNothing() {
    // Use case: A read that hits the end of the stream ends the in-progress read without counting bytes or activity.
    var t = new Throughput(0, 0);
    long start = t.readStarted();
    assertTrue(t.readInProgress());

    t.readFinished(-1, start);
    assertFalse(t.readInProgress());
    assertEquals(t.lastUsed(), Long.MAX_VALUE);
    assertEquals(t.readThroughput(System.currentTimeMillis()), Long.MAX_VALUE);
  }

  @Test
  public void readInProgress_onlyWhileAReadIsWaiting() {
    // Use case: A read is reported as in progress from the moment it starts until it returns.
    var t = new Throughput(0, 0);
    assertFalse(t.readInProgress());

    long start = t.readStarted();
    assertTrue(t.readInProgress());

    t.readFinished(10, start);
    assertFalse(t.readInProgress());
  }

  @Test
  public void readThroughput_countsOnlyTimeSpentWaiting() throws Exception {
    // Use case: Time that passes between reads is not charged to the client, so the rate is the bytes read over the
    // time the reads themselves waited.
    var t = new Throughput(0, 0);
    read(t, 500, 0);
    Thread.sleep(200);
    read(t, 500, 10);

    // The pause between the reads would make this a few thousand bytes per second if it counted.
    long rate = t.readThroughput(System.currentTimeMillis());
    assertTrue(rate > 10_000 && rate <= 100_000, "Expected a rate from the waited time only, got [" + rate + "]");
  }

  @Test
  public void readThroughput_firstReadStartsTheClock() {
    // Use case: The wait for the first byte of an epoch is not measured, so a single read has no rate however long it
    // waited, and later waits are measured from there.
    var t = new Throughput(0, 0);
    read(t, 1_000, 60_000);
    assertEquals(t.readThroughput(System.currentTimeMillis()), Long.MAX_VALUE);

    read(t, 1_000, 1_000);
    long rate = t.readThroughput(System.currentTimeMillis());
    assertTrue(rate > 1_500 && rate <= 2_000, "Expected the rate since the first byte, got [" + rate + "]");
  }

  @Test
  public void readThroughput_withinDelayIsUnmeasured() {
    // Use case: Within the read delay, read throughput is reported as unmeasured whether or not anything was written.
    var t = new Throughput(60_000, 0);
    read(t, 1, 0);
    read(t, 1, 5_000);
    assertEquals(t.readThroughput(System.currentTimeMillis()), Long.MAX_VALUE);

    t.wrote(100);
    assertEquals(t.readThroughput(System.currentTimeMillis()), Long.MAX_VALUE);

    // Once the delay has passed since the first byte, the same reads are measured.
    assertEquals(t.readThroughput(System.currentTimeMillis() + 60_000), 0);
  }

  @Test
  public void readThroughput_writesDoNotAffectTheRate() {
    // Use case: Read throughput is the measured read rate whether or not anything has been written.
    var t = new Throughput(0, 0);
    read(t, 500, 0);
    read(t, 500, 100);
    long before = t.readThroughput(System.currentTimeMillis());
    assertTrue(before > 5_000 && before <= 10_000, "Expected the measured read rate, got [" + before + "]");

    t.wrote(100);
    assertEquals(t.readThroughput(System.currentTimeMillis()), before);
  }

  @Test
  public void readUnblocked_roomGivenDuringAReadShortensItsWait() throws Exception {
    // Use case: A client that had some room is given more while a read waits on it, so the wait counts from the instant
    // the room was given. Room given before a read started changes nothing for that read.
    var t = new Throughput(0, 0);
    read(t, 1_000, 0);

    long start = System.nanoTime() - TimeUnit.SECONDS.toNanos(60);
    t.readUnblocked(System.nanoTime());
    Thread.sleep(100);
    t.readFinished(1_000, start);
    long rate = t.readThroughput(System.currentTimeMillis());
    assertTrue(rate > 2_000 && rate <= 20_000, "Expected the wait since the room was given, got [" + rate + "]");

    // The room given above is older than this read, so the whole second it waited counts.
    var later = new Throughput(0, 0);
    read(later, 1_000, 0);
    later.readUnblocked(System.nanoTime() - TimeUnit.SECONDS.toNanos(60));
    read(later, 1_000, 1_000);
    rate = later.readThroughput(System.currentTimeMillis());
    assertTrue(rate > 1_500 && rate <= 2_000, "Expected the whole wait to count, got [" + rate + "]");
  }

  @Test
  public void resetRead_keepsTheLastActivity() {
    // Use case: Starting a new read epoch leaves the connection's last activity in place, for reads and writes alike.
    var t = new Throughput(0, 0);
    read(t, 500, 0);
    long lastUsed = t.lastUsed();
    t.resetRead();
    assertEquals(t.lastUsed(), lastUsed);

    var written = new Throughput(0, 0);
    written.wrote(500);
    written.resetRead();
    assertEquals(written.lastUsed(), written.lastWroteInstant());
  }

  @Test
  public void resetRead_startsAFreshEpoch() {
    // Use case: After a reset nothing is measured until the new epoch has its own reads, and the rate then comes from
    // those reads alone.
    var t = new Throughput(0, 0);
    read(t, 500_000, 0);
    read(t, 500_000, 100);
    long stale = t.readThroughput(System.currentTimeMillis());
    assertTrue(stale > 1_000_000, "Expected a high rate, got [" + stale + "]");

    // A fresh epoch has the same guard as a brand-new connection.
    t.resetRead();
    assertEquals(t.readThroughput(System.currentTimeMillis()), Long.MAX_VALUE);

    // The first read of the new epoch restarts the clock, so its wait is not measured either.
    read(t, 100, 60_000);
    read(t, 100, 100);
    long fresh = t.readThroughput(System.currentTimeMillis());
    assertTrue(fresh > 1_500 && fresh <= 2_000, "Expected an epoch-local rate, got [" + fresh + "]");
  }

  @Test
  public void resetWriteStartsAFreshEpoch() throws Exception {
    // Use case: After a write reset, write throughput reports no measurement until the new epoch has its own waits.
    var t = new Throughput(0, 0);
    t.wrote(1_000_000);
    waited(t, 20);
    assertNotEquals(t.writeThroughput(), Long.MAX_VALUE);

    t.resetWrite();
    assertEquals(t.writeThroughput(), Long.MAX_VALUE);
  }

  @Test
  public void resetWrite_waitInProgressIsMeasuredFromTheReset() throws Exception {
    // Use case: A wait on the client that is in progress when a write epoch starts counts in the new epoch from the
    // reset on, not from when the wait began.
    var t = new Throughput(0, 0);
    t.writeStarted();
    Thread.sleep(200);
    t.resetWrite();
    t.wrote(1_000);
    t.writeFinished();

    // The time waited before the reset would hold this to a few thousand bytes per second if it counted.
    long rate = t.writeThroughput();
    assertTrue(rate > 5_000, "Expected a rate from the wait since the reset, got [" + rate + "]");
  }

  @Test
  public void throughputInputStream_recordsEachKindOfRead() throws Exception {
    // Use case: Single-byte reads, array reads and skips through ThroughputInputStream are all counted along with the
    // time each one waited, whatever the byte values, and the end of the stream is not.
    var t = new Throughput(0, 0);
    try (var in = new ThroughputInputStream(new SlowInputStream(new byte[6]), t)) {
      assertEquals(in.read(), 0);
      assertEquals(in.read(new byte[2]), 2);
      assertEquals(in.read(new byte[2], 0, 1), 1);
      assertEquals(in.skip(2), 2);
      assertEquals(in.read(), -1);
      assertFalse(t.readInProgress());
    }

    // Six bytes over the three waits after the first read is a low, measurable rate.
    long rate = t.readThroughput(System.currentTimeMillis());
    assertTrue(rate > 5 && rate <= 150, "Expected a rate for all the bytes read, got [" + rate + "]");
  }

  @Test
  public void throughputOutputStream_endsTheWaitWhenAWriteFails() throws Exception {
    // Use case: A write that fails is no longer waiting on the client and its bytes are not counted, so the rate stops
    // falling once the write has thrown.
    var t = new Throughput(0, 0);
    var out = new ThroughputOutputStream(new SlowOutputStream(1), t);
    out.write(1);
    assertThrows(IOException.class, () -> out.write(new byte[2]));

    long rate = t.writeThroughput();
    Thread.sleep(50);
    assertEquals(t.writeThroughput(), rate);
  }

  @Test
  public void throughputOutputStream_recordsEachKindOfWrite() throws Exception {
    // Use case: Single-byte writes and array writes through ThroughputOutputStream reach the delegate and are all
    // counted along with the time each one waited.
    var t = new Throughput(0, 0);
    var delegate = new SlowOutputStream(Integer.MAX_VALUE);
    try (var out = new ThroughputOutputStream(delegate, t)) {
      out.write(1);
      out.write(new byte[]{2, 3});
      out.write(new byte[]{0, 4, 5, 6, 0}, 1, 3);
    }
    assertEquals(delegate.toByteArray(), new byte[]{1, 2, 3, 4, 5, 6});

    // Every byte counts against the time the writes waited, which makes a low, measurable rate.
    long rate = t.writeThroughput();
    assertTrue(rate > 5 && rate <= 100, "Expected a rate for all the bytes written, got [" + rate + "]");
  }

  @Test
  public void writeThroughput_beforeAnyWrite() {
    // Use case: Before anything has been written, write throughput reports no measurement.
    var t = new Throughput(0, 0);
    assertEquals(t.writeThroughput(), Long.MAX_VALUE);
  }

  @Test
  public void writeThroughput_countsOnlyTimeSpentWaiting() throws Exception {
    // Use case: Time that passes between writes is not charged to the client, so the rate is the bytes written over the
    // time the writes themselves waited.
    var t = new Throughput(0, 0);
    long start = System.nanoTime();
    waited(t, 20);
    long elapsed = System.nanoTime() - start;
    t.wrote(1_000);

    Thread.sleep(400);

    start = System.nanoTime();
    waited(t, 20);
    elapsed += System.nanoTime() - start;
    t.wrote(1_000);

    // The time waited is no longer than the two waits took, which it would be if the pause between them counted.
    long rate = t.writeThroughput();
    assertTrue(rate >= 2_000L * 1_000_000_000 / elapsed && rate <= 50_000,
        "Expected a rate from the waited time only, got [" + rate + "]");
  }

  @Test
  public void writeThroughput_delayBoundary() throws Exception {
    // Use case: Write throughput is withheld until the time spent waiting on the client reaches the calculation delay
    // and is reported from then on.
    var withheld = new Throughput(0, 500);
    waited(withheld, 20);
    withheld.wrote(5_000);
    assertEquals(withheld.writeThroughput(), Long.MAX_VALUE);

    var reported = new Throughput(0, 20);
    waited(reported, 50);
    reported.wrote(5_000);
    long rate = reported.writeThroughput();
    assertTrue(rate > 0 && rate <= 100_000, "Expected a rate once the delay was waited out, got [" + rate + "]");
  }

  @Test
  public void writeThroughput_overlappingWaitsAreCountedOnce() throws Exception {
    // Use case: While several writers wait on the client at once, the time is charged to the client once and not once
    // per writer.
    var t = new Throughput(0, 0);
    long start = System.nanoTime();
    t.writeStarted();
    t.writeStarted();
    Thread.sleep(100);
    t.writeFinished();
    t.writeFinished();
    long elapsed = System.nanoTime() - start;
    t.wrote(1_000);

    // The time waited is no longer than the time that passed, which a wait counted per writer would be.
    long rate = t.writeThroughput();
    assertTrue(rate >= 1_000L * 1_000_000_000 / elapsed, "Expected the overlap to count once, got [" + rate + "]");
  }

  @Test
  public void writeThroughput_timeBetweenWritesIsNotCounted() throws Exception {
    // Use case: Time that passes after a write returns is not charged to the client, so a connection that has written
    // and is not waiting on the client has no rate however long ago the write was.
    var t = new Throughput(0, 20);
    t.wrote(100);
    Thread.sleep(50);
    t.wrote(100);
    assertEquals(t.writeThroughput(), Long.MAX_VALUE);
  }

  @Test
  public void writeThroughput_waitInProgressIsCounted() throws Exception {
    // Use case: A wait on the client that has not ended is measured as it goes, with or without bytes written before
    // it, so a client that never takes what it is sent is seen.
    var nothingWritten = new Throughput(0, 20);
    nothingWritten.writeStarted();
    Thread.sleep(50);
    assertEquals(nothingWritten.writeThroughput(), 0);

    var t = new Throughput(0, 20);
    t.wrote(1_000);
    t.writeStarted();
    Thread.sleep(50);
    long rate = t.writeThroughput();
    assertTrue(rate > 0 && rate <= 20_000, "Expected a rate that includes the wait in progress, got [" + rate + "]");
  }

  /**
   * Records a read of the given size that waited the given time on the client.
   */
  private static void read(Throughput t, long numberOfBytes, long waitedMillis) {
    t.readFinished(numberOfBytes, System.nanoTime() - waitedMillis * 1_000_000);
  }

  /**
   * Records a wait of the given time on the client to take bytes.
   */
  private static void waited(Throughput t, long millis) throws InterruptedException {
    t.writeStarted();
    Thread.sleep(millis);
    t.writeFinished();
  }

  /**
   * An in-memory stream whose reads and skips each wait before returning, like a read blocked on a client.
   */
  private static class SlowInputStream extends ByteArrayInputStream {
    private SlowInputStream(byte[] bytes) {
      super(bytes);
    }

    @Override
    public synchronized int read() {
      pause();
      return super.read();
    }

    @Override
    public synchronized int read(byte[] b, int off, int len) {
      pause();
      return super.read(b, off, len);
    }

    @Override
    public synchronized long skip(long n) {
      pause();
      return super.skip(n);
    }

    private void pause() {
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /**
   * An in-memory stream whose writes each wait before returning, like a write blocked on a client. Writes past the
   * given number of them fail after the wait.
   */
  private static class SlowOutputStream extends OutputStream {
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    private int writesAllowed;

    private SlowOutputStream(int writesAllowed) {
      this.writesAllowed = writesAllowed;
    }

    public byte[] toByteArray() {
      return bytes.toByteArray();
    }

    @Override
    public void write(int b) throws IOException {
      pause();
      bytes.write(b);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      pause();
      bytes.write(b, off, len);
    }

    private void pause() throws IOException {
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }

      if (writesAllowed-- <= 0) {
        throw new IOException("The client is gone");
      }
    }
  }
}
