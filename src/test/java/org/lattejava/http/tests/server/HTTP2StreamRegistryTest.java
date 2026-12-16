/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.testng;

import org.lattejava.http.server.internal.h2.*;
import org.lattejava.http.server.internal.h2.HTTP2StreamRegistry.RequestState;

import static org.testng.Assert.*;

/**
 * The stream roster's seal, which a server shutdown uses to make its final GOAWAY true: once the roster has been found
 * empty, no stream may open behind it. Also what the roster reports about the request bodies that have not ended.
 */
public class HTTP2StreamRegistryTest {
  @DataProvider
  public Object[][] writeWaits() {
    // What holds a handler in a write of its response: no send credit from the client, or a writer queue that is full
    // because the client is not reading.
    return new Object[][]{
        {true},
        {false}
    };
  }

  @Test(dataProvider = "writeWaits")
  public void request_state_says_who_the_connection_waits_on(boolean waitsForCredit) throws Exception {
    // Use case: The roster reports whether a connection with unfinished request bodies is waiting on the client or on
    // a handler. A stream whose window is spent waits on its handler, except while that handler is held in a write of
    // its response, which only the client can let go.
    var peerSettings = HTTP2Settings.defaults().withInitialWindowSize(waitsForCredit ? 0 : 100);
    var registry = new HTTP2StreamRegistry(HTTP2Settings.defaults(), peerSettings, null);

    // Nothing is owed with no stream, or with a stream whose request has ended.
    assertEquals(registry.requestState(), RequestState.NONE);
    var ended = registry.lookup(1);
    assertTrue(ended.open());
    ended.applyEvent(HTTP2Stream.Event.RECV_HEADERS_END_STREAM);
    assertEquals(registry.requestState(), RequestState.NONE);

    // A request body with room in its window waits on the client.
    var stream = registry.lookup(3);
    assertTrue(stream.open());
    stream.applyEvent(HTTP2Stream.Event.RECV_HEADERS_NO_END_STREAM);
    assertEquals(registry.requestState(), RequestState.WAITING_ON_CLIENT);

    // With its window spent, it waits on the handler.
    assertTrue(stream.receiveWindow().decrement((int) stream.receiveWindow().available()));
    assertEquals(registry.requestState(), RequestState.WAITING_ON_HANDLER);

    // The queue has room for each write's frame when the write waits for credit, and is full when it doesn't.
    var queue = new ArrayBlockingQueue<HTTP2Frame>(2);
    if (!waitsForCredit) {
      queue.add(new HTTP2Frame.PingFrame(0, new byte[8]));
      queue.add(new HTTP2Frame.PingFrame(0, new byte[8]));
    }

    // A write held on the stream whose request has ended changes nothing: no request bytes are owed on that stream, so
    // a download on it does not make the client answer for the other stream's spent window.
    var endedWrite = startWrite(ended, queue);
    awaitInResponseWrite(ended, endedWrite);
    assertEquals(registry.requestState(), RequestState.WAITING_ON_HANDLER);
    letGo(ended, queue, waitsForCredit);
    assertNull(endedWrite.get(10, TimeUnit.SECONDS));

    // The handler of the open request writes its response and is held in the write. That wait is the client's.
    var written = startWrite(stream, queue);
    awaitInResponseWrite(stream, written);
    assertEquals(registry.requestState(), RequestState.WAITING_ON_CLIENT);

    // Once the client lets the write go it returns, and the wait is the handler's again.
    letGo(stream, queue, waitsForCredit);
    assertNull(written.get(10, TimeUnit.SECONDS));
    assertEquals(registry.requestState(), RequestState.WAITING_ON_HANDLER);

    // The end of the request body leaves nothing owed.
    stream.applyEvent(HTTP2Stream.Event.RECV_DATA_END_STREAM);
    assertEquals(registry.requestState(), RequestState.NONE);
  }

  @Test
  public void seal_refuses_streams_once_roster_is_empty() {
    // Use case: Sealing an empty roster refuses every later stream and keeps its ID out of the last-stream-id a GOAWAY
    // reports, while the ID still counts as seen so the rest of its frames are ignored.
    // Spec: RFC 9113 §6.8.
    var registry = new HTTP2StreamRegistry(HTTP2Settings.defaults(), HTTP2Settings.defaults(), null);

    // A stream that opens and finishes before the seal is counted.
    var first = registry.lookup(1);
    assertTrue(first.open());
    registry.close(1);
    assertTrue(registry.sealIfEmpty());

    // A stream that arrives after the seal is refused.
    var late = registry.lookup(3);
    assertFalse(late.open());
    assertNull(registry.live(3));
    assertEquals(registry.highestOpenedStreamId(), 1);
    assertTrue(registry.isRefused(3));
    assertTrue(registry.liveStreams().isEmpty());

    // The seal holds.
    assertTrue(registry.sealIfEmpty());
  }

  @Test
  public void seal_waits_for_live_streams() {
    // Use case: A roster with a live stream is not sealed, so streams keep opening until the roster empties, and the
    // seal takes effect on the first check after that.
    var registry = new HTTP2StreamRegistry(HTTP2Settings.defaults(), HTTP2Settings.defaults(), null);

    // With one stream live, the seal is refused and another stream still opens.
    assertTrue(registry.lookup(1).open());
    assertFalse(registry.sealIfEmpty());
    assertTrue(registry.lookup(3).open());
    assertEquals(registry.highestOpenedStreamId(), 3);

    // One of the two finishing isn't enough.
    registry.close(1);
    assertFalse(registry.sealIfEmpty());

    // The roster seals once the last one is gone, however it left.
    registry.reset(3);
    assertTrue(registry.sealIfEmpty());
    assertFalse(registry.lookup(5).open());
  }

  /** Waits until the handler of {@code stream} is inside the write that {@code written} reports on. */
  private static void awaitInResponseWrite(HTTP2Stream stream, Future<Throwable> written) throws InterruptedException {
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
    while (!stream.inResponseWrite()) {
      assertFalse(written.isDone(), "The write returned without being let go");
      assertTrue(System.nanoTime() < deadline, "The write never started");
      Thread.sleep(1);
    }
  }

  /** Does what a client does to let a held write go: grants send credit, or reads a frame off the writer's queue. */
  private static void letGo(HTTP2Stream stream, BlockingQueue<HTTP2Frame> queue, boolean waitsForCredit)
      throws InterruptedException {
    if (waitsForCredit) {
      stream.sendWindow().increment(10);
    } else {
      queue.take();
    }
  }

  /** Starts a handler's write of a response body on {@code stream}. The result is null once the write has returned. */
  private static CompletableFuture<Throwable> startWrite(HTTP2Stream stream, BlockingQueue<HTTP2Frame> queue) {
    var output = new HTTP2OutputStream(stream, HTTP2WriterThread.forQueue(queue), 16_384);
    var written = new CompletableFuture<Throwable>();
    Thread.ofVirtual().start(() -> {
      try {
        output.write(new byte[10]);
        output.flush();
        written.complete(null);
      } catch (Throwable t) {
        written.complete(t);
      }
    });
    return written;
  }
}
