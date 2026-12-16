/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal.h2;

import module java.base;
import module org.lattejava.http;

import java.lang.System.Logger.Level;

import org.lattejava.http.server.internal.*;

/**
 * Per-connection HTTP/2 state and lifecycle. Owns the socket I/O, frame codec, HPACK context, and the frame dispatch
 * loop. After the SETTINGS exchange, constructs and wires the handler collaborators —
 * {@link HTTP2StreamRegistry}, {@link HTTP2ConnectionFrameHandler}, {@link HTTP2HeaderFrameHandler},
 * {@link HTTP2DataFrameHandler}, {@link HTTP2RSTStreamFrameHandler}, {@link HTTP2WindowUpdateFrameHandler} —
 * then enters the §4.10 dispatch loop.
 *
 * <p>Threading model:
 * <ul>
 *   <li>The calling thread (reader thread) runs {@link #run()}, reads all inbound frames via {@link HTTP2FrameReader},
 *       and dispatches to {@link HTTP2FrameHandler} implementations. HEADERS arrive pre-assembled — CONTINUATION
 *       reassembly happens inside the reader, not here.</li>
 *   <li>A single {@link HTTP2WriterThread} serializes all outbound frames to the socket. It exits when it
 *       dequeues the writer-shutdown sentinel (a GoawayFrame with lastStreamId == -1).</li>
 *   <li>Each request spawns a handler virtual-thread (via {@link HTTP2HeaderFrameHandler}) that runs the application
 *       {@link HTTPHandler}, then enqueues response HEADERS and DATA frames to the writer queue.</li>
 * </ul>
 *
 * @author Daniel DeGroff
 */
public class HTTP2Connection extends BaseHTTPConnection implements Runnable {
  // The size of the buffer a cleartext connection reads through. A client sends many small frames in one segment, and
  // without the buffer each of them costs two reads of the socket.
  private static final int INPUT_BUFFER_SIZE = 8 * 1024;

  // The teardown reads and discards what the peer is still sending for at most this long in total, so a peer that
  // never stops sending can't hold the connection open. A peer still reading the end of a large response keeps sending
  // WINDOW_UPDATE until it has read it all, so this has to cover draining the socket buffers to a slow reader.
  private static final int LINGER_MAX_MILLIS = 30_000;

  // The teardown stops reading once the peer has sent nothing for this long. A peer that is still reading sends
  // WINDOW_UPDATE as it goes, and on a slow link the gap between them can be long.
  private static final int LINGER_QUIET_MILLIS = 1_000;

  private static final System.Logger logger = System.getLogger(HTTP2Connection.class.getName());

  private final HTTPBuffers buffers;

  // Connection-level send window (RFC 9113 §6.9). Shared by every per-stream writer; replenished by the reader thread
  // on a stream-0 WINDOW_UPDATE. Starts at the HTTP/2 default of 65535 octets.
  private final HTTP2Window connectionSendWindow = new HTTP2Window(65535);

  private final HTTPContext context;

  private final AtomicLong handledRequests = new AtomicLong();

  // Active handler virtual-threads. The reader thread adds each one before starting it, and it removes itself in
  // finally. The connection's teardown path interrupts every thread in this set so handlers parked on the writer
  // queue or in HTTP2OutputStream's flow-control wait loop unblock and propagate InterruptedIOException out of the
  // user handler instead of leaking.
  private final Set<Thread> handlerThreads = ConcurrentHashMap.newKeySet();

  // The connection input stream, already wrapped for throughput accounting and positioned immediately after the
  // HTTP/2 connection preface, which ProtocolSelector read and validated before constructing this connection. Buffered
  // on a cleartext connection. A TLS socket already hands out its bytes from the record it decrypted, so a second
  // buffer there would only copy them again.
  private final InputStream inputStream;

  private final Instrumenter instrumenter;

  private final HTTPListenerConfiguration listener;

  private final HTTP2Settings localSettings;

  private final HTTP2Settings peerSettings = HTTP2Settings.defaults();

  private final HTTP2RateLimitsTracker rateLimits;

  // Released when the reader leaves its frame loop. From then on the reader's own teardown half-closes, lingers and
  // closes the socket, so a thread that stopped the writer has nothing left to do.
  private final CountDownLatch readerLeftLoop = new CountDownLatch(1);

  // Set once the connection enters graceful drain: a client GOAWAY arrived with streams still in flight, the
  // maxRequestsPerConnection bound was reached, or the server is shutting down. While true, HTTP2HeaderFrameHandler refuses new streams with
  // REFUSED_STREAM; the dispatch loop exits when the roster empties.
  private volatile boolean draining;

  private volatile boolean evicting;

  // Guards goawaySent together with the enqueue of each GOAWAY, so the shutdown announcement can't be queued after a
  // GOAWAY with a lower last-stream-id (RFC 9113 §6.8: the last-stream-id MUST NOT increase).
  private final Object goawayLock = new Object();

  private boolean goawaySent;

  // Set by shutdown(): the server is closing, so the connection ends with the final shutdown GOAWAY.
  private volatile boolean shuttingDown;

  // Instant of the last stream-addressed inbound frame (streamId != 0). Stream-0 traffic (PING, SETTINGS,
  // WINDOW_UPDATE) intentionally does NOT advance this: it proves the transport works but never extends a lifetime
  // clock, so drip-fed pings cannot hold a wedged connection as a zombie.
  private volatile long lastStreamFrameInstant;

  // The frame reader, promoted from a run()-local to a field so check() can observe the mid-frame marker.
  private volatile HTTP2FrameReader reader;

  // Reader thread handle, captured at the top of run() so the writer thread can interrupt it when it dies.
  private volatile Thread readerThread;

  // The stream roster. Null until after the SETTINGS exchange; shutdown() and goAway() use a null-guard snapshot.
  private volatile HTTP2StreamRegistry registry;

  // The outbound writer: owns the frame queue and the virtual thread that serializes frames to the socket. Built after
  // the SETTINGS exchange in run(); volatile because shutdown() reads it from the acceptor thread.
  private volatile HTTP2WriterThread writer;

  public HTTP2Connection(Socket socket, HTTPServerConfiguration configuration, HTTPContext context, Instrumenter instrumenter,
                         HTTPListenerConfiguration listener, Throughput throughput, InputStream inputStream) throws IOException {
    super(configuration, socket, throughput);
    this.context = context;
    this.instrumenter = instrumenter;
    this.listener = listener;
    this.inputStream = socket instanceof SSLSocket ? inputStream : new BufferedInputStream(inputStream, INPUT_BUFFER_SIZE);
    this.buffers = new HTTPBuffers(configuration);
    this.localSettings = HTTP2Settings.fromConfiguration(configuration.getHTTP2Configuration(), configuration.getMaxRequestHeaderSize());
    this.rateLimits = new HTTP2RateLimitsTracker(configuration.getHTTP2Configuration().getRateLimits());
  }

  @Override
  public void evict(EvictionReason reason) {
    if (evicting) {
      return;
    }
    evicting = true;

    // Never block the reaper: a 0ms enqueue attempt, then a short-lived virtual thread flushes the GOAWAY and ends the
    // connection. If the reader does not leave on its own during the linger, the socket is closed under it: the parked
    // reader wakes with a SocketException, which run() classifies as a DEBUG lifecycle event. MaxAge is a graceful
    // GOAWAY(NO_ERROR); every slow/timeout reason is GOAWAY(ENHANCE_YOUR_CALM).
    HTTP2WriterThread w = writer;
    HTTP2ErrorCode code = reason == EvictionReason.MaxAge ? HTTP2ErrorCode.NO_ERROR : HTTP2ErrorCode.ENHANCE_YOUR_CALM;
    Thread.ofVirtual().name("h2-evict").start(() -> {
      if (w != null) {
        HTTP2StreamRegistry r = registry;
        int lastStreamId = r != null ? r.highestOpenedStreamId() : 0;
        try {
          w.tryEnqueue(new HTTP2Frame.GoawayFrame(lastStreamId, code.value, new byte[0]), 0, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ignore) {
          Thread.currentThread().interrupt();
        }
        w.requestStop();
        if (lingerAfterWriterStop(w, Duration.ofSeconds(1))) {
          return;
        }
      }
      try {
        socket.close();
      } catch (IOException ignore) {
      }
    });
  }

  @Override
  public long getHandledRequests() {
    return handledRequests.get();
  }

  @Override
  public void run() {
    readerThread = Thread.currentThread();

    try {
      // One worker per connection, the same as HTTP/1.1: the reader thread lives exactly as long as the connection. The
      // writer thread and the per-stream handler threads are not workers of their own. Inside the try so that an
      // instrumenter that throws still has the socket closed.
      if (instrumenter != null) {
        instrumenter.workerStarted();
      }

      // 64 KiB userspace buffer between the frame writer and the socket. Without this, every writeFrame
      // hit the socket as a separate write syscall — JFR (2026-05-19) attributed ~13% of writer-thread
      // CPU to SocketDispatcher.write0. The BufferedOutputStream coalesces the frame-header + payload
      // writes of a single writeFrame, AND coalesces multiple writeFrames between explicit flush() calls
      // (Phase 2 of this plan exploits the latter via drainTo batching).
      var out = new BufferedOutputStream(new ThroughputOutputStream(socket.getOutputStream(), throughput), 64 * 1024);

      // Pre-size buffers to our advertised SETTINGS_MAX_FRAME_SIZE so we can read inbound frames the peer
      // sends within the limit we declared and write outbound frames up to the same size. The write buffer
      // may be grown again below if peer SETTINGS advertise a larger MAX_FRAME_SIZE than our own.
      buffers.ensureFrameReadCapacity(localSettings.maxFrameSize());
      buffers.ensureFrameWriteCapacity(localSettings.maxFrameSize());

      var frameWriter = new HTTP2FrameWriter(out, buffers.frameWriteBuffer(), peerSettings::maxFrameSize);
      reader = new HTTP2FrameReader(inputStream, buffers.frameReadBuffer(), localSettings.maxHeaderListSize());

      // Perform the SETTINGS exchange. The client connection preface was already read and validated by ProtocolSelector.
      // The connection-window advertisement rides the same first flight as our SETTINGS (RFC 9113 §6.9.2).
      int connectionWindowSize = configuration.getHTTP2Configuration().getConnectionWindowSize();
      HTTP2Result negotiation = HTTP2Tools.negotiateSettings(reader, frameWriter, out, localSettings, peerSettings,
          connectionWindowSize);
      if (negotiation instanceof HTTP2Result.ConnectionError(HTTP2ErrorCode code)) {
        // The writer thread does not exist yet, so the GOAWAY is written directly, then the output side is half-closed
        // so the kernel sends FIN — h2spec keeps writing preface bytes and a plain close would race into an OS RST.
        if (instrumenter != null) {
          instrumenter.connectionClosed();
        }
        sendGoAwayDirect(frameWriter, out, code);
        try {
          socket.shutdownOutput();
        } catch (IOException ignore) { /* best effort */ }
        return;
      }

      // RFC 9113 §4.2: outbound DATA frames may be up to the peer's SETTINGS_MAX_FRAME_SIZE. Grow the write buffer if
      // the peer accepts larger frames than we configured locally; the frame writer holds a byte[] reference, so it is
      // rebuilt to pick up the new buffer. Safe here — the writer thread has not started yet.
      if (peerSettings.maxFrameSize() > localSettings.maxFrameSize()) {
        buffers.ensureFrameWriteCapacity(peerSettings.maxFrameSize());
        frameWriter = new HTTP2FrameWriter(out, buffers.frameWriteBuffer(), peerSettings::maxFrameSize);
      }

      // Start the writer: it drains its private queue and serializes frames to the socket, exiting on the
      // writer-shutdown sentinel (requestStop). It is stored in a field so the reader can join it before closing
      // the socket, guaranteeing GOAWAY frames are flushed before teardown, and so shutdown() can reach it.
      writer = new HTTP2WriterThread(frameWriter, readerThread);
      writer.start();

      var connectionFlowControl = new HTTP2ConnectionFlowControl(connectionWindowSize, writer);

      HPACKDecoder decoder = new HPACKDecoder(new HPACKDynamicTable(localSettings.headerTableSize()),
          localSettings.maxHeaderListSize());
      HPACKEncoder encoder = new HPACKEncoder(new HPACKDynamicTable(peerSettings.headerTableSize()));

      var headerHandler = new HTTP2HeaderFrameHandler(configuration, connectionSendWindow, context, decoder, encoder,
          handledRequests, handlerThreads, instrumenter, listener, peerSettings, socket, throughput, writer,
          () -> draining);
      var handlers = new HTTP2StreamFrameHandlers(
          connectionFlowControl,
          new HTTP2DataFrameHandler(),
          headerHandler, rateLimits, new HTTP2RSTStreamFrameHandler(), new HTTP2WindowUpdateFrameHandler());
      registry = new HTTP2StreamRegistry(localSettings, peerSettings, handlers);
      var connectionFrameHandler = new HTTP2ConnectionFrameHandler(connectionSendWindow, peerSettings, rateLimits,
          registry, writer);

      try {
        // True from a HEADERS frame without END_STREAM until the roster shows no request side open. Only such a frame
        // opens a request side, so while this is false the client owes no request bytes and the roster isn't scanned to
        // find that out before every frame.
        boolean requestBodies = false;

        frames:
        while (true) {
          if (writer.isClosed()) {
            logger.log(Level.DEBUG, "Writer thread closed; reader exiting");
            break;
          }

          // Keep-alive management (design section 4.2). With live streams the timeout is flat; with zero streams it
          // is the REMAINING idle budget, recomputed every iteration, so no cadence of stream-0 frames (which reset
          // the kernel timer byte-by-byte) can postpone the deadline.
          long keepAliveMillis = configuration.getKeepAliveTimeoutDuration().toMillis();
          long emptySince = registry.emptySince();
          if (emptySince == 0) {
            socket.setSoTimeout((int) Math.min(keepAliveMillis, Integer.MAX_VALUE));
          } else {
            long remaining = keepAliveMillis - (System.currentTimeMillis() - emptySince);
            if (remaining <= 0) {
              idleExpire();
              return;
            }
            socket.setSoTimeout((int) Math.min(remaining, Integer.MAX_VALUE));
          }

          // Read-epoch reset (design section 6, rising-edge rule): because check() is gate-only, the reader resets the
          // read epoch in real time. When no request side is open (between frames the mid-frame marker is necessarily
          // clear) the next blocking read begins a fresh read phase, so its first byte lands in a fresh epoch. Repeated
          // resets across idle iterations are harmless (the counters are already empty); resetting while a request side
          // is open would wipe an in-flight phase, so we do not.
          HTTP2StreamRegistry.RequestState requestState = requestBodies
              ? registry.requestState()
              : HTTP2StreamRegistry.RequestState.NONE;
          if (requestState == HTTP2StreamRegistry.RequestState.NONE) {
            requestBodies = false;
            throughput.resetRead();
          }

          // While the client waits on a handler, the wait for its next frame is the server's until credit is returned.
          // The epoch is not reset for this, or a client could sit on its credit, spend it at once and go unmeasured.
          throughput.readBlocked(requestState == HTTP2StreamRegistry.RequestState.WAITING_ON_HANDLER);

          HTTP2Frame frame;
          try {
            frame = reader.readFrame(); // HEADERS arrives as one complete, assembled header block
          } catch (SocketTimeoutException e) {
            if (reader.frameStartInstant() != 0) {
              // Mid-frame silence for the whole budget: partial bytes are consumed, the stream cannot be resumed.
              logger.log(Level.DEBUG, "Closing HTTP/2 connection: mid-frame stall");
              goAway(HTTP2ErrorCode.ENHANCE_YOUR_CALM);
              return;
            }
            if (registry.emptySince() != 0) {
              idleExpire();
              return;
            }
            continue; // Live streams, clean frame boundary: a quiet client awaiting responses (long-poll). Keep reading.
          } catch (HTTP2FrameReader.FrameSizeException e) {
            goAway(HTTP2ErrorCode.FRAME_SIZE_ERROR); // §4.2
            break;
          } catch (HTTP2FrameReader.HeaderListSizeException e) {
            goAway(HTTP2ErrorCode.ENHANCE_YOUR_CALM); // CVE-2024-27316
            break;
          } catch (HTTP2FrameReader.ProtocolException e) {
            goAway(HTTP2ErrorCode.PROTOCOL_ERROR); // §5.4.1
            break;
          }

          // The writer closed while this read was waiting, so nothing more can be sent. The frame is not processed.
          if (writer.isClosed()) {
            logger.log(Level.DEBUG, "Writer thread closed; reader exiting");
            break;
          }

          if (frame.streamId() != 0) {
            lastStreamFrameInstant = System.currentTimeMillis();
          }

          // Write-epoch reset (design section 6, rising-edge rule): snapshot the write gate before dispatch; if a
          // response phase just began (the gate went from closed to open — a completed request just entered
          // HALF_CLOSED_REMOTE) start a fresh write epoch. Overlapping responses share the epoch (leniency is
          // acceptable); resetting while the gate was already open would wipe an in-flight phase, so we only reset on
          // the rising edge.
          boolean writeGateWasOpen = registry.anyResponsePending();

          // Set before the frame is handled, so the roster is scanned again once the stream this frame opens is in it.
          if (frame instanceof HTTP2Frame.HeadersFrame && (frame.flags() & HTTP2Frame.FLAG_END_STREAM) == 0) {
            requestBodies = true;
          }

          HTTP2FrameHandler handler = frame.streamId() == 0 ? connectionFrameHandler : registry.lookup(frame.streamId());
          HTTP2Result result = handler.handleFrame(frame);

          if (!writeGateWasOpen && registry.anyResponsePending()) {
            throughput.resetWrite();
          }

          switch (result) {
            case HTTP2Result.Ok ignored -> {
            }
            case HTTP2Result.StreamError(int id, HTTP2ErrorCode code) -> {
              // RFC 9113 §8.1.1 — a malformed request is a stream error of type PROTOCOL_ERROR. Only HEADERS and DATA
              // carry a request, so a refused stream, a flow-control violation or a bad PRIORITY or WINDOW_UPDATE is
              // not a bad request.
              boolean requestFrame = frame instanceof HTTP2Frame.HeadersFrame || frame instanceof HTTP2Frame.DataFrame;
              if (instrumenter != null && code == HTTP2ErrorCode.PROTOCOL_ERROR && requestFrame) {
                instrumenter.badRequest();
              }

              if (!rstStream(id, code)) {
                logger.log(Level.DEBUG, "Closing HTTP/2 connection: too many stream errors on streams being handled");
                goAway(HTTP2ErrorCode.ENHANCE_YOUR_CALM);
                break frames;
              }
            }
            case HTTP2Result.ConnectionError(HTTP2ErrorCode code) -> {
              goAway(code);
              break frames;
            }
            case HTTP2Result.Shutdown ignored -> {
              if (registry.liveStreams().isEmpty()) {
                return; // Peer GOAWAY with nothing in flight — exit now.
              }
              draining = true; // Serve what is open; refuse new streams; exit when the roster empties.
            }
          }

          // Drain completion (client GOAWAY) and the request-count bound (design section 4.8). The Nth request is
          // served; the GOAWAY announces no more will be accepted; draining mode refuses stragglers.
          if (draining && registry.liveStreams().isEmpty()) {
            return;
          }
          if (!draining && handledRequests.get() >= configuration.getMaxRequestsPerConnection()) {
            logger.log(Level.DEBUG, "Reached maxRequestsPerConnection [{0}]; draining with GOAWAY(NO_ERROR)",
                configuration.getMaxRequestsPerConnection());
            goAway(HTTP2ErrorCode.NO_ERROR);
            draining = true;
          }
        }
      } catch (EOFException e) {
        // The client closed (or half-closed) without a GOAWAY. Common and clean — no GOAWAY back; the peer is gone.
        logger.log(Level.DEBUG, "HTTP/2 client closed the connection without GOAWAY: [{0}]", e.getMessage());
      } catch (SocketTimeoutException e) {
        // Safety net only: the reader loop consumes SO_TIMEOUT itself (idle expiry, mid-frame stall). Reaching here
        // means a timeout escaped the loop's own handling — treat it as a quiet teardown.
        logger.log(Level.DEBUG, "HTTP/2 connection timed out waiting for frames");
      } catch (SocketException | SSLException e) {
        // Local close (eviction, server shutdown) or TLS teardown — a lifecycle event, not a server bug.
        logger.log(Level.DEBUG, "HTTP/2 connection closed: [{0}]", e.getMessage());
      } catch (IOException e) {
        logger.log(Level.DEBUG, "HTTP/2 connection ended", e);
      } catch (Throwable t) {
        logger.log(Level.ERROR, "Unhandled exception in HTTP/2 reader; emitting GOAWAY(INTERNAL_ERROR)", t);
        goAway(HTTP2ErrorCode.INTERNAL_ERROR);
      } finally {
        readerLeftLoop.countDown();

        // A server shutdown that ends here (the roster emptied while reading) still owes the peer its final GOAWAY.
        if (shuttingDown) {
          sendFinalShutdownGoaway(writer);
        }
        // Signal the writer thread to exit cleanly. If the writer has already closed, this is a no-op.
        writer.requestStop();
      }
    } catch (Exception e) {
      logger.log(Level.DEBUG, "HTTP/2 connection ended", e);
    } finally {
      // Wait for the writer to flush its queue (including any GOAWAY) before closing the socket. join() is a no-op if
      // the writer was never started (e.g. a failure before the SETTINGS exchange).
      if (writer != null) {
        writer.join(Duration.ofSeconds(5));
      }
      // Interrupt any handler virtual-threads still parked on the writer queue or in the per-stream send-window
      // wait loop — the connection is dead and they would otherwise hang until JVM exit. Each handler propagates
      // InterruptedIOException out of its write path and exits via its own finally.
      for (Thread t : handlerThreads) {
        t.interrupt();
      }
      // Graceful TCP teardown: shut down the output side (sends FIN to the peer, after a close_notify on TLS), read
      // and discard what the peer is still sending, then close. Closing with unread bytes in the receive buffer, or
      // before bytes already on their way arrive, makes the OS answer with a TCP RST: the peer sees "connection reset
      // by peer" and can lose frames it has not read yet. The half-close fails when the socket is already closed or
      // already half-closed, which is fine.
      try {
        socket.shutdownOutput();
      } catch (Exception ignore) {
      }

      // The read ends at the peer's end of stream, after LINGER_QUIET_MILLIS of silence (the timeout is an
      // IOException), or after LINGER_MAX_MILLIS in total. Closing the socket or interrupting this thread also ends
      // it, which is how the server's shutdown deadline stops it.
      try {
        socket.setSoTimeout(LINGER_QUIET_MILLIS);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(LINGER_MAX_MILLIS);
        byte[] discard = new byte[4096];
        //noinspection StatementWithEmptyBody
        while (System.nanoTime() < deadline && inputStream.read(discard) != -1) {
        }
      } catch (IOException ignore) {
      }
      try {
        socket.close();
      } catch (IOException ignore) {
      }

      if (instrumenter != null) {
        instrumenter.workerStopped();
      }
    }
  }

  /**
   * Starts a graceful shutdown (RFC 9113 §6.8) and returns without blocking, even when the peer has stopped reading and
   * the writer queue is full. New streams are refused with REFUSED_STREAM from this call on, and a drain thread
   * announces the shutdown with a {@code GOAWAY(NO_ERROR)} carrying the maximum stream-id. Streams
   * already open keep running until their responses finish; then a final {@code GOAWAY(NO_ERROR)} carrying the highest
   * stream-id the server processed is sent, the writer flushes, and the connection closes. The maximum-id announcement
   * comes first because a HEADERS frame may be in the reader between its draining check and opening the stream; the
   * final GOAWAY covers it. Once the drain finds the roster empty it seals it, so a stream that tries to open after
   * that is refused and never handled, and the final GOAWAY is right to leave it out.
   * <p>
   * {@link HTTPServerAcceptorThread} waits for the connection's thread until the shutdown duration runs out and then
   * interrupts it, which is the hard stop for a stream that never finishes.
   */
  @Override
  public void shutdown() {
    // shutdown() runs on the acceptor thread; writer is null until the SETTINGS exchange builds it. Before that no stream
    // can exist, so just close.
    HTTP2WriterThread w = writer;
    if (w == null) {
      try {
        socket.close();
      } catch (IOException ignore) {
      }
      return;
    }

    draining = true;
    shuttingDown = true;
    Thread.ofVirtual().name("h2-drain").start(() -> {
      announceShutdown(w);
      drainAndClose(w);
    });
  }

  // The announcement GOAWAY of a server shutdown, carrying the maximum stream-id. It is queued from the drain thread
  // and not from shutdown(), because the enqueue waits when the writer queue is full (a peer that stopped reading) and
  // the acceptor thread has every other connection still to shut down. The drain thread queues the final GOAWAY only
  // after this returns, so the announcement always comes first. The reader's own exit may queue the final GOAWAY
  // before this runs; goawaySent is then set and the announcement is skipped.
  private void announceShutdown(HTTP2WriterThread w) {
    synchronized (goawayLock) {
      // A connection that already sent its GOAWAY has named its last stream, and announcing 2^31-1 would raise it.
      if (!goawaySent) {
        w.enqueueOrCloseWriter(new HTTP2Frame.GoawayFrame(Integer.MAX_VALUE, HTTP2ErrorCode.NO_ERROR.value, new byte[0]));
      }
    }
  }

  /**
   * Waits for the open streams to finish, sends the final GOAWAY, flushes the writer, and then ends the reader's
   * blocking read so run() tears the connection down. Stops early if the connection closes on its own first.
   */
  private void drainAndClose(HTTP2WriterThread w) {
    while (!w.isClosed() && !socket.isClosed()) {
      // Sealing makes the empty roster final: a HEADERS frame the reader is about to open a stream for is refused
      // instead, so the final GOAWAY can't leave out a stream that goes on to be handled.
      HTTP2StreamRegistry r = registry;
      if (r != null && r.sealIfEmpty()) {
        break;
      }
      try {
        Thread.sleep(20);
      } catch (InterruptedException e) {
        return;
      }
    }

    if (w.isClosed() || socket.isClosed()) {
      return;
    }

    sendFinalShutdownGoaway(w);
    w.requestStop();

    // The writer may still be sending the end of a large response to a slow reader. The shutdown deadline still bounds
    // this wait: it interrupts the reader, which closes the socket and ends the writer.
    if (lingerAfterWriterStop(w, Duration.ofMillis(LINGER_MAX_MILLIS))) {
      return;
    }

    // The reader has not left its frame loop: the peer sent nothing during the linger, or the writer did not end in
    // time and there was no linger. Wake the reader: half-closing the input ends its read with EOF and run() goes on to
    // its teardown. An SSLSocket shuts its input, which also wakes the reader, and then throws because the peer sent no
    // close_notify; closing it after that is harmless.
    try {
      socket.shutdownInput();
    } catch (Exception e) {
      try {
        socket.close();
      } catch (IOException ignore) {
      }
    }
  }

  // The final GOAWAY of a server shutdown, carrying the highest stream-id the server opened. Skipped if another GOAWAY
  // already went out, since a later GOAWAY must not raise the last-stream-id.
  private void sendFinalShutdownGoaway(HTTP2WriterThread w) {
    synchronized (goawayLock) {
      if (goawaySent) {
        return;
      }
      goawaySent = true;
      HTTP2StreamRegistry r = registry;
      int lastStreamId = r != null ? r.highestOpenedStreamId() : 0;
      w.enqueueOrCloseWriter(new HTTP2Frame.GoawayFrame(lastStreamId, HTTP2ErrorCode.NO_ERROR.value, new byte[0]));
    }
  }

  @Override
  protected long lastProgressInstant() {
    // Both scalars are 0 only before any stream exists; processing() is false then, so the guard never divides by an
    // empty history. Once a stream opens, its HEADERS set lastStreamFrameInstant.
    // A handler reading a request body is progress too: no frame moves while it works through a full window.
    HTTP2StreamRegistry r = registry;
    long lastBodyReadInstant = r != null ? r.lastBodyReadInstant() : 0;
    return Math.max(Math.max(lastStreamFrameInstant, throughput.lastWroteInstant()), lastBodyReadInstant);
  }

  @Override
  protected boolean processing() {
    HTTP2StreamRegistry r = registry;
    return r != null && r.emptySince() == 0;
  }

  @Override
  protected boolean readingRequest() {
    HTTP2FrameReader fr = reader;
    HTTP2StreamRegistry r = registry;
    // Between frames the client is held to the read floor only while it is the one being waited on, not a handler.
    return (fr != null && fr.frameStartInstant() != 0)
        || (r != null && r.requestState() == HTTP2StreamRegistry.RequestState.WAITING_ON_CLIENT);
  }

  @Override
  protected boolean writingResponse() {
    HTTP2StreamRegistry r = registry;
    return r != null && r.anyResponsePending();
  }

  private void goAway(HTTP2ErrorCode code) {
    // An error code ends the connection because of a fault, which is what connectionClosed reports. NO_ERROR is an
    // expected close: idle expiry or the request-count bound. Counted ahead of the idempotence check so a fault on a
    // connection that is already draining still counts; every caller stops reading after an error, so this runs at
    // most once per connection. Evictions never come through here; the acceptor counts those. A fault found after the
    // writer closed is not counted: the connection was already ending.
    if (code != HTTP2ErrorCode.NO_ERROR && instrumenter != null && !writer.isClosed()) {
      instrumenter.connectionClosed();
    }

    synchronized (goawayLock) {
      if (goawaySent) {
        return; // Idempotent — only one GOAWAY per connection, apart from the shutdown announcement.
      }
      goawaySent = true;
      // Use the highest opened client stream-id. A stream refused while draining is not counted.
      // lastStreamId == -1 is reserved as the writer-shutdown sentinel and must never be used for a real GOAWAY.
      HTTP2StreamRegistry r = registry;
      int lastStreamId = r != null ? r.highestOpenedStreamId() : 0;
      writer.enqueueOrCloseWriter(new HTTP2Frame.GoawayFrame(lastStreamId, code.value, new byte[0]));
    }
  }

  private void idleExpire() {
    logger.log(Level.DEBUG, "Idle keep-alive expired; closing with GOAWAY(NO_ERROR)");
    goAway(HTTP2ErrorCode.NO_ERROR);
  }

  /**
   * The start of the lingering close for a thread other than the reader that has just requested the writer's stop.
   * Waits up to {@code writerWait} for the writer to flush, half-closes the output so the peer reads the end of the
   * stream right after the last frame, and gives the reader a moment to leave its frame loop on its own: the peer
   * answers with its own end of stream, or sends another frame and the reader sees that the writer has stopped.
   *
   * <p>The wait is for the reader to leave the loop, which takes a whole frame, not for bytes to arrive. A peer whose
   * frame takes longer than the wait to arrive, such as a large DATA frame on a slow link, is still mid-frame when the
   * wait ends. The caller then ends the read under it, and that peer's later bytes are answered with a reset.
   *
   * @param writerWait How long to wait for the writer to flush what is queued before giving up on the half-close.
   * @return True when the reader has left its frame loop. Its teardown then reads what the peer is still sending and
   *     closes the socket, and the caller must leave the socket alone. False when the caller has to end the reader's
   *     read itself.
   */
  private boolean lingerAfterWriterStop(HTTP2WriterThread w, Duration writerWait) {
    // Half-close only once the writer thread has ended. While it is blocked in a write to a peer that stopped reading,
    // a half-close on a TLS socket waits behind that write and can't be interrupted.
    if (!w.join(writerWait)) {
      return false;
    }

    // Fails when the socket is already closed, or when the reader's teardown half-closed it first.
    try {
      socket.shutdownOutput();
    } catch (Exception ignore) {
    }

    try {
      return readerLeftLoop.await(LINGER_QUIET_MILLIS, TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return false;
    }
  }

  /**
   * Sends a stream-level error by enqueueing an RST_STREAM frame for {@code streamId}. Use this for stream errors (RFC
   * 9113 §5.4.2), not connection errors.
   *
   * @return False when the peer has provoked too many resets of streams that were being handled, and the connection
   *     must be closed.
   */
  private boolean rstStream(int streamId, HTTP2ErrorCode code) {
    // Sending RST_STREAM closes the stream. A stream still in the roster has a handler that may be blocked reading the
    // body; release it and the concurrency slot. Close it before the RST_STREAM is queued: a handler queues a response
    // header block under the stream's send lock, after the state change that a closed stream refuses, and the reset
    // takes that lock. A block already on its way is queued first and no header block can follow the RST_STREAM.
    HTTP2Stream stream = registry.live(streamId);
    if (stream != null) {
      stream.reset();
    }
    writer.enqueueOrCloseWriter(new HTTP2Frame.RSTStreamFrame(streamId, code.value));

    // The reset freed a concurrency slot, but the handler keeps running until it next touches the request or response.
    // A peer that provokes these resets could otherwise run handlers without limit (CVE-2025-8671), so they count
    // against the same limit as the resets the peer sends itself (CVE-2023-44487).
    return stream == null || !rateLimits.recordRstStream();
  }

  /**
   * Writes a GOAWAY frame directly to the wire — bypassing the writer queue. Used only during the connection preamble
   * phase (before the writer virtual-thread is started) to ensure the peer receives the error frame before the TCP
   * connection is closed.
   */
  private void sendGoAwayDirect(HTTP2FrameWriter frameWriter, OutputStream out, HTTP2ErrorCode code) {
    try {
      // Preamble-phase only: the registry does not exist yet, so no stream was ever opened — lastStreamId is 0.
      HTTP2StreamRegistry r = registry;
      int lastStreamId = r != null ? r.highestOpenedStreamId() : 0;
      frameWriter.writeFrame(new HTTP2Frame.GoawayFrame(lastStreamId, code.value, new byte[0]));
      out.flush();
    } catch (IOException ignore) {
      // Best-effort: if the peer already closed, suppress the write error.
    }
  }

}
