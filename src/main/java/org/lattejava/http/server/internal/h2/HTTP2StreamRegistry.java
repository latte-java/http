/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal.h2;

import module java.base;

/**
 * The stream roster for one connection: live streams, recently-closed and recently-reset memory, the highest client stream-id seen, the
 * highest one opened, and the MAX_CONCURRENT_STREAMS bound. The registry classifies stream IDs and materializes stream objects — it never
 * interprets frames; all frame policy lives in {@link HTTP2Stream}.
 *
 * <p>Threading: {@link #lookup}, {@link #open} and {@link #refuse} are reader-thread-only. {@link #close} and
 * {@link #reset} may be called from handler virtual-threads (completion cleanup), so the recently-closed and
 * recently-reset memories are each guarded by their own lock.
 * {@link #highestOpenedStreamId()} is read by the acceptor thread during shutdown.
 */
public class HTTP2StreamRegistry {
  private static final int MAX_RECENTLY_CLOSED = 100;

  private static final int MAX_RECENTLY_RESET = 100;

  private final HTTP2StreamFrameHandlers handlers;

  private final AtomicInteger highestOpenedStreamId = new AtomicInteger();

  private final AtomicInteger highestSeenStreamId = new AtomicInteger();

  private final HTTP2Settings localSettings;

  private final Map<Integer, HTTP2Stream> openStreams = new ConcurrentHashMap<>();

  private final HTTP2Settings peerSettings;

  private final Deque<Integer> recentlyClosed = new ArrayDeque<>(MAX_RECENTLY_CLOSED + 1);

  // Streams the server reset that may still have a header block from the peer in flight. RFC 9113 §5.1 has an endpoint
  // that sent RST_STREAM ignore frames the peer sent before the reset arrived, and lets it treat frames that arrive
  // much later as an error. Both bounds follow from that: only the most recent resets are kept, so a peer that provokes
  // resets cannot grow this, and an entry is consumed by the one header block it excuses (a request has at most its
  // trailers left to send), so any further HEADERS on the ID is the reused stream ID it is for any other closed stream.
  private final Deque<Integer> recentlyReset = new ArrayDeque<>(MAX_RECENTLY_RESET + 1);

  // Set and read by the reader thread only.
  private boolean localSettingsAcknowledged;

  // Set by sealIfEmpty() and read by open(), both under this registry's monitor.
  private boolean sealed;

  // The instant the roster last became empty (or the registry's construction), or 0 while streams are live. Volatile,
  // updated on open/close/remove and read by the idle-budget loop and the reaper. A benign race with a concurrent
  // close is acceptable — both readers are advisory.
  private volatile long emptySince;

  public HTTP2StreamRegistry(HTTP2Settings localSettings, HTTP2Settings peerSettings, HTTP2StreamFrameHandlers handlers) {
    this.localSettings = localSettings;
    this.peerSettings = peerSettings;
    this.handlers = handlers;
    this.emptySince = System.currentTimeMillis();
  }

  /**
   * Records that the client acknowledged the server's SETTINGS frame, and applies the server's
   * SETTINGS_INITIAL_WINDOW_SIZE to the streams that opened before it did. Only the first call does anything.
   * Reader-thread-only.
   * <p>
   * RFC 9113 §6.9.2 — until the client has the server's SETTINGS, it sends against the protocol's default window, so a
   * stream that opens before the acknowledgment starts with at least that much (see {@link #materialize}). The client
   * changed the window of each of its open streams by the difference when it applied the setting, and the same change
   * is made here. A smaller window can leave a stream's window negative: the client may send nothing more on that
   * stream until the handler has read the excess, and the credit for it has been returned (§6.9.3).
   */
  public void acknowledgeLocalSettings() {
    if (localSettingsAcknowledged) {
      return;
    }

    localSettingsAcknowledged = true;
    int delta = localSettings.initialWindowSize() - HTTP2Settings.DEFAULT_INITIAL_WINDOW_SIZE;
    if (delta < 0) {
      for (HTTP2Stream stream : openStreams.values()) {
        stream.receiveWindow().increment(delta);
      }
    }
  }

  /**
   * @return True when any live stream has a completed request awaiting or receiving its response.
   */
  public boolean anyResponsePending() {
    for (HTTP2Stream stream : openStreams.values()) {
      if (stream.state() == HTTP2Stream.State.HALF_CLOSED_REMOTE) {
        return true;
      }
    }
    return false;
  }

  /**
   * Removes {@code streamId} from the roster and records it in recently-closed memory (the RST_STREAM path and
   * fully-closed handler completion). A no-op when the stream is no longer in the roster.
   */
  public void close(int streamId) {
    // Only a live stream gains closed-stream memory. A stream the server already reset stays out of it when its handler
    // finishes, so the peer's in-flight frames are ignored.
    if (openStreams.remove(streamId) == null) {
      return;
    }
    if (openStreams.isEmpty()) {
      emptySince = System.currentTimeMillis();
    }
    synchronized (recentlyClosed) {
      // Idempotent: the send path releases the slot when END_STREAM is enqueued and the handler-thread cleanup runs
      // afterward as a fallback, so a stream can be closed twice.
      if (recentlyClosed.contains(streamId)) {
        return;
      }
      recentlyClosed.addLast(streamId);
      if (recentlyClosed.size() > MAX_RECENTLY_CLOSED) {
        recentlyClosed.removeFirst();
      }
    }
  }

  /**
   * Forgets that the server reset {@code streamId}, so that only one late header block is ignored on it.
   *
   * @return True when {@code streamId} was reset by the server recently and no header block has arrived on it since.
   */
  public boolean consumeReset(int streamId) {
    synchronized (recentlyReset) {
      return recentlyReset.remove((Integer) streamId);
    }
  }

  /**
   * @return The instant the roster last became empty (or the registry's construction), or 0 while streams are live.
   *     Approximate under concurrent close - the readers are advisory (idle budget, reaper).
   */
  public long emptySince() {
    return emptySince;
  }

  /**
   * @return The highest stream ID passed to {@link #open}, which is the last-stream-id a GOAWAY reports. A stream
   *     refused while the connection drains never counts, so the peer knows it was not processed (RFC 9113 §6.8).
   */
  public int highestOpenedStreamId() {
    return highestOpenedStreamId.get();
  }

  /**
   * @return True when {@code streamId} was refused by {@link #refuse}: seen, but above every opened stream. No stream is
   *     opened once a connection drains, so this covers every stream refused during the drain.
   */
  public boolean isRefused(int streamId) {
    return streamId > highestOpenedStreamId.get() && streamId <= highestSeenStreamId.get();
  }

  /**
   * @return The instant a handler last read bytes of the request body of a live stream, or 0 if none has.
   */
  public long lastBodyReadInstant() {
    long last = 0;
    for (HTTP2Stream stream : openStreams.values()) {
      HTTP2InputStream body = stream.body();
      if (body != null) {
        last = Math.max(last, body.lastReadInstant());
      }
    }
    return last;
  }

  /**
   * @return The live stream for {@code streamId}, or {@code null} if it is not in the roster.
   */
  public HTTP2Stream live(int streamId) {
    return openStreams.get(streamId);
  }

  public Collection<HTTP2Stream> liveStreams() {
    return openStreams.values();
  }

  /**
   * Returns the stream for {@code streamId}: the live one, or a transient flyweight in the RFC 9113 state the ID is in
   * — CLOSED (remembered) if recently closed, CLOSED (forgotten) if at-or-below the highest seen ID, IDLE above it.
   */
  public HTTP2Stream lookup(int streamId) {
    HTTP2Stream stream = openStreams.get(streamId);
    if (stream != null) {
      return stream;
    }

    boolean rememberedClosed;
    synchronized (recentlyClosed) {
      rememberedClosed = recentlyClosed.contains(streamId);
    }
    if (rememberedClosed) {
      return materialize(streamId, HTTP2Stream.State.CLOSED, true);
    }

    if (streamId <= highestSeenStreamId.get()) {
      return materialize(streamId, HTTP2Stream.State.CLOSED, false);
    }

    return materialize(streamId, HTTP2Stream.State.IDLE, false);
  }

  /**
   * Registers an opening stream. Bumps the highest seen ID even when refusing at the MAX_CONCURRENT_STREAMS cap — the
   * ID is consumed either way, so a retry on the same ID is a monotonicity PROTOCOL_ERROR (RFC 9113 permits retrying a
   * refused request only on a new stream).
   * <p>
   * Once {@link #sealIfEmpty()} has sealed the roster, every stream is refused and its ID stays out of
   * {@link #highestOpenedStreamId()}, like a stream refused while the connection drains. Synchronized with the seal so
   * that a stream can't open after the roster was found empty.
   */
  public synchronized boolean open(HTTP2Stream stream) {
    int streamId = stream.streamId();
    highestSeenStreamId.getAndUpdate(cur -> Math.max(cur, streamId));
    if (sealed) {
      return false;
    }

    highestOpenedStreamId.getAndUpdate(cur -> Math.max(cur, streamId));

    if (openStreams.size() >= localSettings.maxConcurrentStreams()) {
      return false;
    }
    openStreams.put(streamId, stream);
    emptySince = 0;

    return true;
  }

  /**
   * Records {@code streamId} as seen without opening it: the stream was refused because the connection is draining.
   * The peer may have sent more frames on it before it learned of the refusal, and {@link #lookup} now classifies those
   * as frames on a closed stream instead of an idle one. The ID stays out of {@link #highestOpenedStreamId()}.
   */
  public void refuse(int streamId) {
    highestSeenStreamId.getAndUpdate(cur -> Math.max(cur, streamId));
  }

  /**
   * Remembers {@code streamId} as recently reset without touching the roster, so that {@link #consumeReset} can excuse
   * a header block the peer already had in flight. For a stream that was reset before it was ever registered: one
   * refused at the MAX_CONCURRENT_STREAMS cap.
   */
  public void rememberReset(int streamId) {
    synchronized (recentlyReset) {
      recentlyReset.addLast(streamId);
      if (recentlyReset.size() > MAX_RECENTLY_RESET) {
        recentlyReset.removeFirst();
      }
    }
  }

  /**
   * Answers, in one pass over the live streams, what the connection is waiting on for the request bodies that have
   * not ended. The reader thread asks before each frame and the reaper asks on each check, so both use the same
   * definition. They ask at different instants, so their answers can differ.
   *
   * @return The state of the open request sides. See {@link RequestState}.
   */
  public RequestState requestState() {
    boolean open = false;
    for (HTTP2Stream stream : openStreams.values()) {
      HTTP2Stream.State s = stream.state();
      if (s == HTTP2Stream.State.OPEN || s == HTTP2Stream.State.HALF_CLOSED_LOCAL) {
        if (stream.receiveWindow().available() > 0 || stream.inResponseWrite()) {
          return RequestState.WAITING_ON_CLIENT;
        }
        open = true;
      }
    }
    return open ? RequestState.WAITING_ON_HANDLER : RequestState.NONE;
  }

  /**
   * Removes {@code streamId} from the roster after the server sent RST_STREAM on it, and remembers it as recently reset
   * so that {@link #consumeReset} can excuse a header block the peer already had in flight. It gains no closed-stream
   * memory, so late DATA is ignored too. A no-op when the stream is no longer in the roster. May be called from the
   * reader thread and from handler virtual-threads.
   */
  public void reset(int streamId) {
    if (openStreams.remove(streamId) == null) {
      return;
    }
    if (openStreams.isEmpty()) {
      emptySince = System.currentTimeMillis();
    }
    rememberReset(streamId);
  }

  /**
   * Seals the roster if no stream is live, so that no stream can open from here on. A server shutdown calls this before
   * its final GOAWAY: the last-stream-id it then reports is final, and a request that arrives a moment later is refused
   * instead of being handled after the peer was told it would not be (RFC 9113 §6.8).
   *
   * @return True when the roster is sealed.
   */
  public synchronized boolean sealIfEmpty() {
    if (openStreams.isEmpty()) {
      sealed = true;
    }
    return sealed;
  }

  private HTTP2Stream materialize(int streamId, HTTP2Stream.State state, boolean remembered) {
    // RFC 9113 §6.9.2 — a client that doesn't have the server's SETTINGS yet may send a whole default window, however
    // small the configured one is. See acknowledgeLocalSettings().
    int receiveWindow = localSettingsAcknowledged
        ? localSettings.initialWindowSize()
        : Math.max(localSettings.initialWindowSize(), HTTP2Settings.DEFAULT_INITIAL_WINDOW_SIZE);
    return new HTTP2Stream(streamId, state, remembered, receiveWindow, peerSettings.initialWindowSize(), handlers, this);
  }

  /**
   * What a connection is waiting on for its request bodies that have not ended.
   */
  public enum RequestState {
    /**
     * No live stream has its request side open: the client owes no request bytes.
     */
    NONE,

    /**
     * The client owes request bytes and is the one being waited on. It has room to send in some stream's window, or a
     * handler is in a write of its response, where the client decides how long it stays: by withholding send credit or
     * by not reading. The second case counts however full the request's own window is, or a client could stop a handler
     * in a write, fill the request's window, and be held to no rate at all.
     * <p>
     * The second case can't tell a client that stalls the write from one that paces it, so it also holds while the
     * client is reading the response. The minimum read throughput then applies to the bytes the client sends, and the
     * response bytes it takes don't count toward it.
     */
    WAITING_ON_CLIENT,

    /**
     * The client owes request bytes and can't send any: every open request's window is spent and no handler is in a
     * write. The next bytes wait on a handler reading.
     */
    WAITING_ON_HANDLER
  }
}
