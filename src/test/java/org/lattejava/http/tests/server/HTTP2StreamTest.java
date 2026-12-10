/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.testng;

import org.lattejava.http.server.internal.h2.*;

import static org.testng.Assert.*;

/**
 * A stream's own bookkeeping against the roster: how a reset by the server is recorded when the stream's handler
 * finishes at the same moment.
 */
public class HTTP2StreamTest {
  @Test
  public void reset_is_recorded_before_finishing_handler_can_close_stream() throws Exception {
    // Use case: A handler that finishes while the server resets its stream can't record the stream as closed in the
    // ordinary way, so the stream is remembered as reset and one late header block from the peer is still excused.
    // Spec: RFC 9113 §5.1.
    var handlerThread = new AtomicReference<Thread>();
    var registry = new HTTP2StreamRegistry(HTTP2Settings.defaults(), HTTP2Settings.defaults(), null) {
      @Override
      public void reset(int streamId) {
        // The handler's completion runs after the stream is marked closed and before the roster records the reset.
        HTTP2Stream stream = live(streamId);
        Thread thread = Thread.ofPlatform().start(() -> {
          if (stream.state() == HTTP2Stream.State.CLOSED) {
            stream.close();
          } else {
            stream.deregister();
          }
        });
        handlerThread.set(thread);

        // The roster goes on once the handler has either finished or is held out by the stream.
        while (thread.getState() != Thread.State.BLOCKED && thread.getState() != Thread.State.TERMINATED) {
          Thread.onSpinWait();
        }
        super.reset(streamId);
      }
    };

    // Open a request stream and reset it, as the reader does for a stream error.
    HTTP2Stream stream = registry.lookup(1);
    assertTrue(stream.open());
    stream.applyEvent(HTTP2Stream.Event.RECV_HEADERS_NO_END_STREAM);
    stream.reset();
    handlerThread.get().join();

    // The stream left the roster as a reset one: a late header block isn't a frame on a closed stream, and it is
    // excused once.
    assertNull(registry.live(1));
    var lateTrailers = new HTTP2Frame.HeadersFrame(1, HTTP2Frame.FLAG_END_STREAM, new byte[0]);
    assertTrue(registry.consumeReset(1));
    assertEquals(registry.lookup(1).handleFrame(lateTrailers),
        new HTTP2Result.ConnectionError(HTTP2ErrorCode.PROTOCOL_ERROR));
  }

  @Test
  public void reset_removes_stream_from_roster_while_holding_stream_monitor() {
    // Use case: Resetting a stream marks it closed and removes it from the roster as one step under the stream's
    // monitor, and the stream is then remembered as reset.
    // Spec: RFC 9113 §5.1.
    var monitorHeld = new AtomicReference<Boolean>();
    var registry = new HTTP2StreamRegistry(HTTP2Settings.defaults(), HTTP2Settings.defaults(), null) {
      @Override
      public void reset(int streamId) {
        monitorHeld.set(Thread.holdsLock(live(streamId)));
        super.reset(streamId);
      }
    };

    HTTP2Stream stream = registry.lookup(1);
    assertTrue(stream.open());
    stream.applyEvent(HTTP2Stream.Event.RECV_HEADERS_NO_END_STREAM);
    stream.reset();

    assertEquals(monitorHeld.get(), Boolean.TRUE);
    assertEquals(stream.state(), HTTP2Stream.State.CLOSED);
    assertNull(registry.live(1));
    assertTrue(registry.consumeReset(1));
  }
}
