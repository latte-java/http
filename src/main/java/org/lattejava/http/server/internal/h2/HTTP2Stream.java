/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal.h2;

import module java.base;
import module org.lattejava.http;

/**
 * Per-stream state — RFC 9113 §5.1 state machine plus send/receive window counters. Synchronized for cross-thread
 * safety: the connection reader updates state via applyEvent. Window state lives in two {@link HTTP2Window} fields:
 * handler threads acquire from the send window; the reader thread debits and replenishes the receive window and
 * updates state.
 *
 * @author Daniel DeGroff
 */
public class HTTP2Stream implements HTTP2FrameHandler {
  /**
   * The number of DATA frames a stream's body pipe holds for a handler that has not read them yet.
   */
  public static final int BODY_PIPE_CAPACITY = 16;

  private final HTTP2StreamFrameHandlers handlers;

  private final HTTP2Window receiveWindow;

  private final HTTP2StreamRegistry registry;

  private final boolean remembered;

  // Orders this stream's response header blocks against a reset by the server. See sendLock().
  private final Object sendLock = new Object();

  private final HTTP2Window sendWindow;

  private final int streamId;

  private long declaredContentLength = -1; // -1 means unset

  private volatile BlockingQueue<byte[]> pipe;

  private long receivedDataBytes;

  // The HTTPRequest associated with this stream. Set by the connection reader once the initial HEADERS block has been
  // decoded and the request constructed. Used by the trailers path so the reader can deliver request trailers to the
  // same HTTPRequest the handler thread is processing (RFC 9113 §8.1).
  private volatile HTTPRequest request;

  private State state;

  /**
   * Full constructor used by {@link HTTP2StreamRegistry} and the new frame-handler path (Task 5+).
   */
  public HTTP2Stream(int streamId, State initialState, boolean remembered, int initialReceiveWindow, int initialSendWindow,
                     HTTP2StreamFrameHandlers handlers, HTTP2StreamRegistry registry) {
    this.streamId = streamId;
    this.state = initialState;
    this.remembered = remembered;
    this.receiveWindow = new HTTP2Window(initialReceiveWindow);
    this.sendWindow = new HTTP2Window(initialSendWindow);
    this.handlers = handlers;
    this.registry = registry;
  }

  private static State transition(State s, Event e) {
    return switch (s) {
      case IDLE -> switch (e) {
        case RECV_HEADERS_NO_END_STREAM, SEND_HEADERS_NO_END_STREAM -> State.OPEN;
        case RECV_HEADERS_END_STREAM -> State.HALF_CLOSED_REMOTE;
        case SEND_HEADERS_END_STREAM -> State.HALF_CLOSED_LOCAL;
        case SEND_RST_STREAM, RECV_RST_STREAM -> State.CLOSED;
        default -> throw new IllegalStateException("Event [" + e + "] illegal in state [IDLE]");
      };
      case OPEN -> switch (e) {
        case RECV_DATA_NO_END_STREAM, SEND_DATA_NO_END_STREAM, RECV_HEADERS_NO_END_STREAM, SEND_HEADERS_NO_END_STREAM ->
            State.OPEN;
        case RECV_DATA_END_STREAM, RECV_HEADERS_END_STREAM -> State.HALF_CLOSED_REMOTE;
        case SEND_DATA_END_STREAM, SEND_HEADERS_END_STREAM -> State.HALF_CLOSED_LOCAL;
        case RECV_RST_STREAM, SEND_RST_STREAM -> State.CLOSED;
      };
      case HALF_CLOSED_LOCAL -> switch (e) {
        case RECV_DATA_NO_END_STREAM, RECV_HEADERS_NO_END_STREAM -> State.HALF_CLOSED_LOCAL;
        case RECV_DATA_END_STREAM, RECV_HEADERS_END_STREAM, RECV_RST_STREAM, SEND_RST_STREAM -> State.CLOSED;
        default -> throw new IllegalStateException("Event [" + e + "] illegal in state [HALF_CLOSED_LOCAL]");
      };
      case HALF_CLOSED_REMOTE -> switch (e) {
        case SEND_DATA_NO_END_STREAM, SEND_HEADERS_NO_END_STREAM -> State.HALF_CLOSED_REMOTE;
        case SEND_DATA_END_STREAM, SEND_HEADERS_END_STREAM, RECV_RST_STREAM, SEND_RST_STREAM -> State.CLOSED;
        default -> throw new IllegalStateException("Event [" + e + "] illegal in state [HALF_CLOSED_REMOTE]");
      };
      case CLOSED -> throw new IllegalStateException("Event [" + e + "] illegal in state [CLOSED]");
    };
  }

  public synchronized void applyEvent(Event event) {
    state = transition(state, event);
  }

  /**
   * Applies a SEND_*_END_STREAM {@code event} right after the END_STREAM-bearing frame is queued to the writer, so a
   * stream that has left the roster always has its final frame queued, and releases this stream's
   * MAX_CONCURRENT_STREAMS slot when that send closes the stream entirely. RFC 9113 §5.1.2 —
   * the peer counts the stream as closed as soon as the frame arrives and may immediately open a replacement, so
   * delaying the roster release until handler-thread cleanup causes spurious REFUSED_STREAM at the cap. A no-op when
   * the stream is already closed (e.g. reset by the client) — the RST path owns that cleanup.
   */
  public synchronized void applySendEndStream(Event event) {
    try {
      applyEvent(event);
    } catch (IllegalStateException ignored) {
      return;
    }

    if (state == State.CLOSED) {
      close();
    }
  }

  /**
   * Removes this stream from the roster and records closed-stream memory. Called from the reader thread (RST_STREAM
   * path) and from handler virtual-threads (fully-closed completion path).
   */
  public void close() {
    registry.close(streamId);
  }

  /**
   * Closes this stream after the server sent RST_STREAM (RFC 9113 §5.4.2). Marks it CLOSED so the handler's response
   * is suppressed, removes it from the roster as recently reset so frames the peer already had in flight are ignored
   * (§5.1), fails a handler's read of the body (see {@link #abortBody}), and closes the send window so a handler
   * waiting for send credit fails its write. Called from the reader thread.
   *
   * <p>This waits for a handler that is queueing a response header block on this stream, so that the block is in the
   * writer queue before the RST_STREAM the caller queues next (see {@link #sendLock()}).
   */
  public void reset() {
    synchronized (sendLock) {
      synchronized (this) {
        if (state != State.CLOSED) {
          state = transition(state, Event.SEND_RST_STREAM);
        }

        // The roster removal shares the monitor with the state change. A handler that finishes now can't observe
        // CLOSED and close the stream as an ordinary one before it is remembered as reset, which would turn frames the
        // peer already had in flight into a connection error. The lock order is stream, then registry, as in
        // applySendEndStream.
        deregisterReset();
      }
    }
    sendWindow.close();
    abortBody();
  }

  /**
   * Fails the handler's read of the request body because the stream was reset by either side before the body ended.
   * Body data the handler has not read yet is dropped. Called from the reader thread, the only producer on the pipe,
   * so the offer after the clear always has room and the reader never waits on a handler that is not reading.
   */
  public void abortBody() {
    BlockingQueue<byte[]> pipe = this.pipe;
    if (pipe != null) {
      pipe.clear();
      pipe.offer(HTTP2InputStream.resetSentinel());
    }
  }

  /**
   * Returns {@code true} if the total received DATA bytes match the declared content-length (or no content-length was
   * declared). Called when END_STREAM arrives to detect under-delivery.
   */
  public synchronized boolean dataLengthMatches() {
    return declaredContentLength == -1 || receivedDataBytes == declaredContentLength;
  }

  /**
   * Removes this stream from the roster because the server is sending RST_STREAM on it, and remembers it as recently
   * reset so a header block the peer already had in flight is ignored (RFC 9113 §5.1). Unlike {@link #reset}, this
   * leaves the stream's state, send window and body alone, so it is also safe on a handler virtual-thread.
   */
  public void deregisterReset() {
    registry.reset(streamId);
  }

  /**
   * Hands a piece of the request body, or the marker for its end, to the handler, waiting up to {@code timeoutMillis}
   * for room in the body pipe. The wait is bounded because the caller is the connection's reader thread: a handler that
   * never reads its body must not hold up every other stream on the connection.
   *
   * @param chunk         The data of a DATA frame, or {@link HTTP2InputStream#eofSentinel()} for the end of the body.
   * @param timeoutMillis How long to wait for the handler to make room, in milliseconds.
   * @return False when the handler made no room in time, and the caller must reset the stream. True otherwise,
   *     including when the reader was interrupted because the connection is closing.
   */
  public boolean offerBody(byte[] chunk, long timeoutMillis) {
    BlockingQueue<byte[]> pipe = this.pipe;
    if (pipe == null) {
      return true;
    }

    try {
      return pipe.offer(chunk, timeoutMillis, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return true;
    }
  }

  /**
   * Validates {@code frame} against this stream's RFC 9113 §5.1 state (the design §5 matrix) and delegates legal frames
   * to the per-connection handlers. Frame-type rate limits run before state validation, preserving today's check
   * ordering (flood frames aimed at dead streams still count).
   */
  @Override
  public HTTP2Result handleFrame(HTTP2Frame frame) {
    return switch (frame) {
      case HTTP2Frame.HeadersFrame f -> handleHeaders(f);
      case HTTP2Frame.DataFrame f -> handleData(f);
      case HTTP2Frame.WindowUpdateFrame f -> handleWindowUpdate(f);
      case HTTP2Frame.RSTStreamFrame f -> handleRST(f);
      case HTTP2Frame.PriorityFrame f -> f.streamDependency() == streamId
          ? new HTTP2Result.StreamError(streamId, HTTP2ErrorCode.PROTOCOL_ERROR) // §5.3.1 — a stream cannot depend on itself
          : HTTP2Result.OK;                                                      // §5.3 advisory, legal in every state
      case HTTP2Frame.PushPromiseFrame ignored -> new HTTP2Result.ConnectionError(HTTP2ErrorCode.PROTOCOL_ERROR);
      default -> HTTP2Result.OK; // UnknownFrame §5.5; SETTINGS/PING/GOAWAY never route here
    };
  }

  /**
   * Accumulates the number of DATA bytes received on this stream and checks against the declared content-length (RFC
   * 9113 §8.1.2.6). Returns {@code true} if the running total does not exceed the declared length; returns
   * {@code false} if the declared length has been exceeded (caller must RST_STREAM immediately).
   */
  public synchronized boolean incrementDataCount(int n) {
    receivedDataBytes += n;
    return declaredContentLength == -1 || receivedDataBytes <= declaredContentLength;
  }

  /**
   * Records this stream as refused because the connection is draining. It is never registered with the roster, and
   * frames the peer already sent on it are ignored.
   */
  public void refuse() {
    registry.refuse(streamId);
  }

  /**
   * Remembers this stream as reset when it was refused before it was ever registered, so that the trailers the peer
   * already sent on it are ignored.
   */
  public void rememberReset() {
    registry.rememberReset(streamId);
  }

  /**
   * Registers this stream with the roster; false means the MAX_CONCURRENT_STREAMS cap refused it.
   */
  public boolean open() {
    return registry.open(this);
  }

  public BlockingQueue<byte[]> pipe() {
    return pipe;
  }

  public HTTP2Window receiveWindow() {
    return receiveWindow;
  }

  public HTTPRequest request() {
    return request;
  }

  /**
   * The lock that orders this stream's response header blocks against a reset by the server. A handler holds it from
   * the state change that allows a header block until that block is in the writer queue, and {@link #reset()} holds it
   * around its own state change. A header block is therefore either queued before the reset, and so ahead of the
   * RST_STREAM that follows the reset, or not sent at all (RFC 9113 §5.1).
   *
   * <p>Only the senders of a header block and {@link #reset()} take this lock. The wait for room in the writer queue
   * happens under it and never under this stream's monitor, so reading the state, or changing it for a frame from the
   * peer, never waits on a full queue. {@link #reset()} does wait, for as long as it takes to queue this stream's
   * header block. That includes the header blocks of other streams that are queued ahead of it.
   *
   * <p>Lock order: this lock, then this stream's monitor, then the registry's memory of closed and reset streams. And:
   * this lock, then the encoder's monitor, then the writer queue. Nothing takes this lock while it holds another lock.
   *
   * @return The lock to hold while a response header block is sent on this stream.
   */
  public Object sendLock() {
    return sendLock;
  }

  public HTTP2Window sendWindow() {
    return sendWindow;
  }

  public synchronized void setDeclaredContentLength(long value) {
    declaredContentLength = value;
  }

  public void setPipe(BlockingQueue<byte[]> pipe) {
    this.pipe = pipe;
  }

  public void setRequest(HTTPRequest request) {
    this.request = request;
  }

  public synchronized State state() {
    return state;
  }

  public int streamId() {
    return streamId;
  }

  private HTTP2Result handleData(HTTP2Frame.DataFrame frame) {
    // RFC 9113 §6.9 — connection-level flow control applies to every DATA frame regardless of stream state.
    HTTP2Result connectionResult = handlers.connectionFlowControl().onData(frame.flowControlledLength());
    if (!(connectionResult instanceof HTTP2Result.Ok)) {
      return connectionResult;
    }

    // Empty-DATA flood guard runs before state checks, as today.
    if (frame.data().length == 0 && (frame.flags() & HTTP2Frame.FLAG_END_STREAM) == 0 && handlers.rateLimits().recordEmptyData()) {
      return new HTTP2Result.ConnectionError(HTTP2ErrorCode.ENHANCE_YOUR_CALM);
    }

    return switch (state()) {
      case IDLE -> (streamId & 1) == 1
          ? new HTTP2Result.ConnectionError(HTTP2ErrorCode.PROTOCOL_ERROR)  // §5.1 — DATA on an idle client stream
          : HTTP2Result.OK;                                                 // even IDs: ignore per §6.1
      case CLOSED -> remembered
          ? new HTTP2Result.ConnectionError(HTTP2ErrorCode.STREAM_CLOSED)   // §5.1 — recently closed
          : HTTP2Result.OK;                                                 // forgotten: ignore per §6.1
      case HALF_CLOSED_REMOTE -> new HTTP2Result.StreamError(streamId, HTTP2ErrorCode.STREAM_CLOSED); // §5.1
      case OPEN, HALF_CLOSED_LOCAL -> handlers.dataHandler().handle(this, frame);
    };
  }

  private HTTP2Result handleHeaders(HTTP2Frame.HeadersFrame f) {
    return switch (state()) {
      case IDLE -> (streamId & 1) == 0
          ? new HTTP2Result.ConnectionError(HTTP2ErrorCode.PROTOCOL_ERROR)  // §5.1.1 — client streams are odd
          : handlers.headerHandler().handleNewStream(this, f);
      case CLOSED -> {
        if (remembered) {
          yield new HTTP2Result.ConnectionError(HTTP2ErrorCode.STREAM_CLOSED);  // §5.1
        }
        // §6.8, §5.1 — trailers the peer sent before it learned the stream was refused or reset are ignored, not a
        // reused stream ID. A reset stream is excused one such block.
        yield registry.isRefused(streamId) || registry.consumeReset(streamId)
            ? handlers.headerHandler().handleIgnoredStream(f)
            : new HTTP2Result.ConnectionError(HTTP2ErrorCode.PROTOCOL_ERROR);   // §5.1.1 monotonicity
      }
      case OPEN, HALF_CLOSED_LOCAL -> (f.flags() & HTTP2Frame.FLAG_END_STREAM) != 0
          ? handlers.headerHandler().handleTrailers(this, f)
          : rejectHeaders(f, HTTP2ErrorCode.PROTOCOL_ERROR); // §8.1 — trailers without END_STREAM are malformed
      case HALF_CLOSED_REMOTE -> rejectHeaders(f, HTTP2ErrorCode.STREAM_CLOSED); // §5.1
    };
  }

  private HTTP2Result handleRST(HTTP2Frame.RSTStreamFrame f) {
    // Rapid-reset guard (CVE-2023-44487) runs before state checks, as today.
    if (handlers.rateLimits().recordRstStream()) {
      return new HTTP2Result.ConnectionError(HTTP2ErrorCode.ENHANCE_YOUR_CALM);
    }
    return switch (state()) {
      case IDLE -> new HTTP2Result.ConnectionError(HTTP2ErrorCode.PROTOCOL_ERROR); // §6.4 — RST on an idle stream
      case CLOSED -> HTTP2Result.OK;                                               // benign either way
      default -> handlers.rstStreamHandler().handle(this, f);
    };
  }

  private HTTP2Result handleWindowUpdate(HTTP2Frame.WindowUpdateFrame f) {
    // WINDOW_UPDATE flood guard runs before state checks, as today.
    if (handlers.rateLimits().recordWindowUpdate()) {
      return new HTTP2Result.ConnectionError(HTTP2ErrorCode.ENHANCE_YOUR_CALM);
    }
    return switch (state()) {
      case IDLE -> (streamId & 1) == 1
          ? new HTTP2Result.ConnectionError(HTTP2ErrorCode.PROTOCOL_ERROR)  // §5.1
          : HTTP2Result.OK;
      case CLOSED -> HTTP2Result.OK;                                        // §6.9 — tolerated after close
      default -> handlers.windowUpdateHandler().handle(this, f);
    };
  }

  /**
   * Rejects a header block this stream's state does not allow with a stream error of {@code code}. The block is decoded
   * first and its fields discarded: RFC 9113 §4.3 requires every header block to be decoded so the connection's HPACK
   * dynamic table stays synchronized. A block that fails to decode is a connection error instead.
   */
  private HTTP2Result rejectHeaders(HTTP2Frame.HeadersFrame f, HTTP2ErrorCode code) {
    HTTP2Result result = handlers.headerHandler().handleIgnoredStream(f);
    return result instanceof HTTP2Result.Ok ? new HTTP2Result.StreamError(streamId, code) : result;
  }

  public enum Event {
    RECV_DATA_END_STREAM,
    RECV_DATA_NO_END_STREAM,
    RECV_HEADERS_END_STREAM,
    RECV_HEADERS_NO_END_STREAM,
    RECV_RST_STREAM,
    SEND_DATA_END_STREAM,
    SEND_DATA_NO_END_STREAM,
    SEND_HEADERS_END_STREAM,
    SEND_HEADERS_NO_END_STREAM,
    SEND_RST_STREAM
  }

  public enum State {
    CLOSED,
    HALF_CLOSED_LOCAL,
    HALF_CLOSED_REMOTE,
    IDLE,
    OPEN
  }
}
