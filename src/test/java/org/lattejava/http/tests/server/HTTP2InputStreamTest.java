/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.testng;

import org.lattejava.http.server.internal.h2.*;
import org.lattejava.http.server.io.Throughput;

import static org.testng.Assert.*;

/**
 * The buffer that holds an HTTP/2 request body between the connection's reader thread and the handler, and returns the
 * stream's flow-control credit as the handler reads.
 */
public class HTTP2InputStreamTest {
  private static final int STREAM_ID = 7;

  @DataProvider
  public Object[][] bodyLengths() {
    // The length of a body: none, and some.
    return new Object[][]{
        {0},
        {10}
    };
  }

  @DataProvider
  public Object[][] wakeUps() {
    // How a handler waiting for body data is woken, and what its read does then.
    return new Object[][]{
        {"end"},
        {"abort"},
        {"interrupt"}
    };
  }

  @DataProvider
  public Object[][] windows() {
    // The stream window, and the credit threshold: a window of one byte, one smaller than the buffer's first
    // allocation, ones the buffer has to grow to reach, and the default.
    return new Object[][]{
        {1, 1},
        {7, 3},
        {100, 50},
        {8_192, 4_096},
        {20_000, 10_000},
        {65_535, 32_767},
        {200_000, 1}
    };
  }

  @Test
  public void abort_drops_unread_bytes_and_fails_reads() throws Exception {
    // Use case: A stream is reset while part of its body is unread. The unread bytes are dropped, every later read
    // fails, data that arrives afterward is ignored, and no credit is returned.
    var harness = new Harness(100, 10);
    harness.feed(40, 0);
    assertEquals(harness.body.read(new byte[5]), 5);

    harness.body.abort();
    expectThrows(EOFException.class, () -> harness.body.read(new byte[5]));
    harness.body.append(new byte[20], 0);
    expectThrows(EOFException.class, () -> harness.body.read());
    assertTrue(harness.frames.isEmpty());
  }

  @Test
  public void abort_leaves_a_body_read_to_its_end() throws Exception {
    // Use case: A stream is reset after its body ended and the handler read all of it. The handler still sees the end
    // of the body instead of a failure.
    var harness = new Harness(100, 200);
    harness.feed(10, 0);
    harness.body.end();
    assertEquals(harness.body.readAllBytes().length, 10);

    harness.body.abort();
    assertEquals(harness.body.read(), -1);
  }

  @Test(dataProvider = "bodyLengths")
  public void body_read_to_its_end_stays_at_its_end(int length) throws Exception {
    // Use case: A body has ended and the handler has read all of it, which lets go of the memory that held it. Every
    // later read still reports the end of the body, whatever arrives for the stream afterwards.
    var harness = new Harness(100, 200);
    harness.feed(length, 0);
    harness.body.end();
    byte[] bytes = harness.body.readAllBytes();
    assertEquals(bytes.length, length);
    harness.consumed(bytes, length);
    assertEquals(harness.body.read(), -1);

    // Data, a second end and a reset that arrive late change nothing.
    harness.body.append(new byte[5], 0);
    assertEquals(harness.body.read(new byte[5]), -1);
    harness.body.end();
    harness.body.abort();
    assertEquals(harness.body.read(new byte[5]), -1);
    assertTrue(harness.frames.isEmpty());
  }

  @Test(dataProvider = "wakeUps")
  public void blocked_read_is_woken(String wakeUp) throws Exception {
    // Use case: A handler waiting for body data is woken when the body ends, when the stream is reset, and when its
    // thread is interrupted. It sees the end of the body, a truncated body, and an interrupted read with the thread's
    // interrupt status kept.
    var harness = new Harness(100, 50);
    var outcome = new CompletableFuture<Object>();
    Thread reader = Thread.ofVirtual().start(() -> {
      try {
        outcome.complete(harness.body.read(new byte[10]));
      } catch (IOException e) {
        outcome.complete(e.getClass().getSimpleName() + ":" + Thread.currentThread().isInterrupted());
      }
    });
    awaitWaiting(reader);

    switch (wakeUp) {
      case "end" -> harness.body.end();
      case "abort" -> harness.body.abort();
      default -> reader.interrupt();
    }

    Object expected = switch (wakeUp) {
      case "end" -> -1;
      case "abort" -> "EOFException:false";
      default -> "InterruptedIOException:true";
    };
    assertEquals(outcome.get(30, TimeUnit.SECONDS), expected);
  }

  @Test
  public void credit_is_returned_at_the_threshold() throws Exception {
    // Use case: Credit for what the handler reads is held back until it reaches the threshold, then returned in one
    // WINDOW_UPDATE for all of it, and the stream's window is reopened by the same amount.
    var harness = new Harness(100, 50);
    harness.feed(100, 0);

    // One byte short of the threshold earns nothing.
    assertEquals(harness.body.read(new byte[49]), 49);
    assertTrue(harness.frames.isEmpty());
    assertEquals(harness.window.available(), 0);

    // The byte that reaches it returns everything read so far.
    assertEquals(harness.body.read(new byte[1]), 1);
    assertEquals(harness.frames.poll(), new HTTP2Frame.WindowUpdateFrame(STREAM_ID, 50));
    assertEquals(harness.window.available(), 50);

    // A read well past the threshold returns all of it at once.
    assertEquals(harness.body.read(new byte[50]), 50);
    assertEquals(harness.frames.poll(), new HTTP2Frame.WindowUpdateFrame(STREAM_ID, 50));
    assertEquals(harness.window.available(), 100);
    assertTrue(harness.frames.isEmpty());
  }

  @Test
  public void credit_return_tells_the_throughput_the_client_has_room() throws Exception {
    // Use case: The connection's next read began with the client out of stream window, and a handler's read then
    // returns credit. The wait for that read counts against the client from the instant of the credit, and not at all
    // when the handler's read returned none.
    var throughput = new Throughput(0, 0);
    var window = new HTTP2Window(100);
    var body = new HTTP2InputStream(STREAM_ID, window, 50, throughput, HTTP2WriterThread.forQueue(new LinkedBlockingQueue<>()));
    assertTrue(window.decrement(100));
    body.append(new byte[100], 0);
    long longAgo = System.nanoTime() - TimeUnit.SECONDS.toNanos(60);

    // The connection's first read starts the clock, and its next one begins with the client out of room.
    throughput.readFinished(1_000, System.nanoTime());
    throughput.readBlocked(true);

    // A read short of the threshold returns no credit, so none of that wait is the client's.
    assertEquals(body.read(new byte[49]), 49);
    throughput.readFinished(1_000, longAgo);
    assertEquals(throughput.readThroughput(System.currentTimeMillis()), Long.MAX_VALUE);

    // The read that returns credit starts the client's share of the next wait, which is a moment and not a minute.
    throughput.readBlocked(true);
    awaitClockTick();
    assertEquals(body.read(new byte[1]), 1);
    awaitClockTick();
    throughput.readFinished(1_000, longAgo);
    long rate = throughput.readThroughput(System.currentTimeMillis());
    assertTrue(rate > 1_000 && rate < Long.MAX_VALUE, "Expected the wait since the credit, got [" + rate + "]");
  }

  @Test
  public void credit_return_waiting_on_a_full_writer_queue_holds_up_nothing() throws Exception {
    // Use case: A handler's read has credit to return and the writer's queue is full, so the read waits for room in it.
    // The stream's window is already reopened by then, and the reader thread can still add data, end the body and
    // abort it while the read waits.
    var queue = new ArrayBlockingQueue<HTTP2Frame>(1);
    var ping = new HTTP2Frame.PingFrame(0, new byte[8]);
    queue.add(ping);
    var window = new HTTP2Window(100);
    var body = new HTTP2InputStream(STREAM_ID, window, 50, new Throughput(0, 0), HTTP2WriterThread.forQueue(queue));
    assertTrue(window.decrement(100));
    body.append(new byte[100], 0);

    // The handler's read crosses the threshold and waits for room in the queue.
    var result = new CompletableFuture<>();
    Thread handler = Thread.ofVirtual().start(() -> {
      try {
        result.complete(body.read(new byte[60]));
      } catch (Throwable t) {
        result.complete(t);
      }
    });
    awaitState(handler, Thread.State.TIMED_WAITING);

    // The window is reopened before the frame is queued.
    assertEquals(window.available(), 60);

    // The reader thread is not held up by the waiting read.
    assertTrue(window.decrement(10));
    body.append(new byte[10], 0);
    body.end();
    body.abort();
    assertFalse(result.isDone());

    // With room in the queue the read returns what it read, and its credit is queued.
    assertSame(queue.take(), ping);
    assertEquals(result.get(10, TimeUnit.SECONDS), 60);
    assertEquals(queue.poll(), new HTTP2Frame.WindowUpdateFrame(STREAM_ID, 60));
  }

  @Test
  public void failure_to_return_credit_fails_the_read() throws Exception {
    // Use case: The connection's writer has closed when a read has credit to return. The read fails instead of leaving
    // the client waiting for a WINDOW_UPDATE that was never sent.
    var queue = new LinkedBlockingQueue<HTTP2Frame>();
    var writer = new HTTP2WriterThread(null, Thread.ofVirtual().unstarted(() -> {
    }), queue);
    writer.requestStop();
    writer.run();
    assertTrue(writer.isClosed());

    var window = new HTTP2Window(100);
    var body = new HTTP2InputStream(STREAM_ID, window, 10, new Throughput(0, 0), writer);
    assertTrue(window.decrement(10));
    body.append(new byte[10], 0);

    var e = expectThrows(IOException.class, () -> body.read(new byte[10]));
    assertEquals(e.getMessage(), "Unable to return flow-control credit on HTTP/2 stream [7] because the connection's writer is closed.");
  }

  @Test
  public void interrupt_while_returning_credit_is_an_interrupted_read() throws Exception {
    // Use case: A handler's read is waiting for room in a full writer queue to return its credit when the handler's
    // thread is interrupted. The read fails as an interrupted read with the thread's interrupt status kept, and the
    // writer is not reported as closed.
    var queue = new ArrayBlockingQueue<HTTP2Frame>(1);
    queue.add(new HTTP2Frame.PingFrame(0, new byte[8]));
    var writer = HTTP2WriterThread.forQueue(queue);
    var window = new HTTP2Window(100);
    var body = new HTTP2InputStream(STREAM_ID, window, 50, new Throughput(0, 0), writer);
    assertTrue(window.decrement(100));
    body.append(new byte[100], 0);

    // The handler's read crosses the threshold and waits for room in the queue.
    var interrupted = new AtomicBoolean();
    var result = new CompletableFuture<>();
    Thread handler = Thread.ofVirtual().start(() -> {
      try {
        result.complete(body.read(new byte[60]));
      } catch (Throwable t) {
        interrupted.set(Thread.currentThread().isInterrupted());
        result.complete(t);
      }
    });
    awaitState(handler, Thread.State.TIMED_WAITING);

    handler.interrupt();
    Object outcome = result.get(10, TimeUnit.SECONDS);
    assertEquals(outcome.getClass(), InterruptedIOException.class, String.valueOf(outcome));
    assertTrue(interrupted.get());
    assertFalse(writer.isClosed());
  }

  @Test
  public void no_credit_once_the_body_has_ended() throws Exception {
    // Use case: The client ended the body with a window's worth of it unread. The handler reads all of it and sees its
    // end, and no credit is returned, since the client has nothing left to send.
    var harness = new Harness(100, 50);
    harness.feed(100, 0);
    harness.body.end();

    assertEquals(harness.body.readAllBytes().length, 100);
    assertEquals(harness.body.read(), -1);
    assertTrue(harness.frames.isEmpty());
    assertEquals(harness.window.available(), 0);
  }

  @Test
  public void padding_is_credited_while_a_read_waits() throws Exception {
    // Use case: A handler is waiting for body data when frames that are all padding arrive. Padding below the threshold
    // earns nothing. Once it reaches the threshold its credit is returned by the waiting handler, which goes on waiting
    // and then reads the data that follows.
    var harness = new Harness(100, 50);
    var read = new CompletableFuture<Integer>();
    Thread reader = Thread.ofVirtual().start(() -> {
      try {
        read.complete(harness.body.read(new byte[10]));
      } catch (IOException e) {
        read.completeExceptionally(e);
      }
    });
    awaitWaiting(reader);

    harness.feed(0, 49);
    awaitWaiting(reader);
    assertTrue(harness.frames.isEmpty());

    harness.feed(0, 1);
    assertEquals(harness.frames.poll(30, TimeUnit.SECONDS), new HTTP2Frame.WindowUpdateFrame(STREAM_ID, 50));
    awaitWaiting(reader);
    assertFalse(read.isDone());

    harness.feed(3, 0);
    assertEquals(read.get(30, TimeUnit.SECONDS), Integer.valueOf(3));
  }

  @Test(dataProvider = "windows")
  public void random_appends_and_reads_keep_order_and_credit(int window, int threshold) throws Exception {
    // Use case: Data arrives and is read in random amounts, some of it padded, so that the buffer fills to the window,
    // wraps, grows and empties many times. Every byte is read once and in order, and at every step the bytes held, the
    // credit not yet returned and the room left in the window add up to the window.
    var harness = new Harness(window, threshold);
    var random = new Random(window);
    byte[] scratch = new byte[window];
    for (int step = 0; step < 5_000; step++) {
      int room = (int) harness.window.available();
      if (room > 0 && (harness.held() == 0 || random.nextBoolean())) {
        // Fill the window exactly now and then, so the buffer is seen at its largest.
        // Every frame has data, so there is always something to read when the window is spent.
        int length = random.nextInt(4) == 0 ? room : 1 + random.nextInt(room);
        int padding = random.nextInt(4) == 0 ? random.nextInt(length) : 0;
        harness.feed(length - padding, padding);
        harness.drainCredit();
      } else {
        int length = 1 + random.nextInt(Math.min(window, harness.held() + 10));
        int expected = Math.min(length, harness.held());
        assertEquals(harness.body.read(scratch, 0, length), expected);
        harness.consumed(scratch, expected);

        // A read returns the credit it and the padding before it earned, once that reaches the threshold.
        harness.drainCredit();
        long unreturned = harness.read + harness.padded - harness.credited;
        assertTrue(unreturned < threshold, "Credit of [" + unreturned + "] was held back at a threshold of [" + threshold + "]");
      }

      long unreturned = harness.read + harness.padded - harness.credited;
      assertEquals(harness.window.available() + harness.held() + unreturned, window);
    }
  }

  @Test
  public void reader_and_handler_threads_keep_order_and_credit() throws Exception {
    // Use case: The connection's reader thread adds data as fast as the stream's window allows while a handler thread
    // reads it in random amounts. Every byte is read once and in order, and when the body ends the credit returned
    // matches the room that was reopened in the window.
    int window = 65_535;
    int total = 4 * 1024 * 1024;
    var harness = new Harness(window, window / 2);
    var failure = new CompletableFuture<Void>();
    Thread producer = Thread.ofVirtual().start(() -> {
      try {
        var random = new Random(1);
        int sent = 0;
        while (sent < total) {
          int room = (int) harness.window.available();
          if (room == 0) {
            Thread.onSpinWait();
            continue;
          }

          int length = Math.min(1 + random.nextInt(Math.min(room, 16_384)), total - sent);
          harness.feed(length, 0);
          sent += length;
        }
        harness.body.end();
        failure.complete(null);
      } catch (Throwable t) {
        failure.completeExceptionally(t);
      }
    });

    var random = new Random(2);
    byte[] scratch = new byte[window];
    int read;
    while ((read = harness.body.read(scratch, 0, 1 + random.nextInt(window))) != -1) {
      harness.consumed(scratch, read);
    }

    failure.get(30, TimeUnit.SECONDS);
    producer.join();
    harness.drainCredit();
    assertEquals(harness.read, total);
    assertEquals(harness.window.available(), window - (total - harness.credited));
  }

  /** Waits until {@code thread} is parked in a wait. Fails if the thread ends or never parks. */
  /** Returns once the clock has moved on, so that two instants taken either side of this call differ. */
  private static void awaitClockTick() {
    long start = System.nanoTime();
    while (System.nanoTime() == start) {
      Thread.onSpinWait();
    }
  }

  /** Waits until {@code thread} is parked in {@code state}. Fails if the thread ends or never gets there. */
  private static void awaitState(Thread thread, Thread.State state) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (thread.getState() != state) {
      assertNotEquals(thread.getState(), Thread.State.TERMINATED, "The thread ended without parking");
      assertTrue(System.nanoTime() < deadline, "The thread never parked, its state is [" + thread.getState() + "]");
      Thread.sleep(1);
    }
  }

  private static void awaitWaiting(Thread thread) throws InterruptedException {
    awaitState(thread, Thread.State.WAITING);
  }

  /**
   * A body with its stream window and the frames its reads queue, plus the bookkeeping a test needs to check the bytes
   * and the credit. The bytes fed count up from zero, so the next byte a read should return is always known.
   */
  private static class Harness {
    final HTTP2InputStream body;
    final BlockingQueue<HTTP2Frame> frames = new LinkedBlockingQueue<>();
    final HTTP2Window window;
    long credited;
    volatile long fed;
    long padded;
    long read;

    Harness(int window, int threshold) {
      this.window = new HTTP2Window(window);
      this.body = new HTTP2InputStream(STREAM_ID, this.window, threshold, new Throughput(0, 0), HTTP2WriterThread.forQueue(frames));
    }

    /** Checks {@code length} bytes a read returned against the bytes that were fed, and counts them. */
    void consumed(byte[] bytes, int length) {
      for (int i = 0; i < length; i++) {
        if (bytes[i] != (byte) (read + i)) {
          fail("Byte [" + (read + i) + "] of the body was [" + bytes[i] + "]");
        }
      }
      read += length;
    }

    /** Counts the credit of the WINDOW_UPDATE frames queued since the last call. */
    void drainCredit() {
      HTTP2Frame frame;
      while ((frame = frames.poll()) != null) {
        var update = (HTTP2Frame.WindowUpdateFrame) frame;
        assertEquals(update.streamId(), STREAM_ID);
        assertTrue(update.windowSizeIncrement() > 0);
        credited += update.windowSizeIncrement();
      }
    }

    /** Adds a DATA frame the way the connection does: taken from the stream's window first, then handed to the body. */
    void feed(int length, int padding) {
      assertTrue(window.decrement(length + padding), "The window has no room for [" + (length + padding) + "] bytes");
      byte[] data = new byte[length];
      for (int i = 0; i < length; i++) {
        data[i] = (byte) (fed + i);
      }
      fed += length;
      padded += padding;
      body.append(data, padding);
    }

    /** The bytes fed and not read yet. */
    int held() {
      return (int) (fed - read);
    }
  }
}
