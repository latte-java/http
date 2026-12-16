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
 * HTTP/2 implementation of {@link HTTPOutputProtocol}. On the first write or flush the response status and headers
 * are HPACK-encoded and enqueued as a HEADERS frame (lazy emission preserves bidi-streaming); body bytes flow into an
 * {@link HTTP2OutputStream} that fragments DATA frames under flow control. Trailers ride a trailing HEADERS frame.
 *
 * <p>RFC 9113 §8.1 — HEADERS must precede DATA. This class enforces that invariant.
 */
public class HTTP2OutputProtocol implements HTTPOutputProtocol {
  private static final System.Logger logger = System.getLogger(HTTP2OutputProtocol.class.getName());

  private final HTTP2Window connectionSendWindow;

  private final HPACKEncoder encoder;

  private final HTTP2Settings peerSettings;

  private final HTTPResponse response;

  private final HTTP2Stream stream;

  private final Throughput throughput;

  private final HTTP2WriterThread writer;

  private HTTP2OutputStream sink;

  private boolean streamReset;

  private boolean wroteToClient;

  public HTTP2OutputProtocol(HTTPResponse response, HTTP2Stream stream, HPACKEncoder encoder, HTTP2WriterThread writer,
                             HTTP2Window connectionSendWindow, HTTP2Settings peerSettings, Throughput throughput) {
    this.response = response;
    this.stream = stream;
    this.encoder = encoder;
    this.writer = writer;
    this.connectionSendWindow = connectionSendWindow;
    this.peerSettings = peerSettings;
    this.throughput = throughput;
  }

  @Override
  public OutputStream commitHeaders(boolean closing, boolean suppressBody) {
    // Shared response-splitting choke point with h1.1 (see HTTPTools.validateResponse) — reject CR/LF/NUL before
    // anything is HPACK-encoded. RFC 9113 §8.2.1 forbids these octets in field values, and an unvalidated value
    // could be smuggled through an h2→h1 translating intermediary. The IAE propagates before any frame is enqueued,
    // so HTTP2HandlerDelegate's catch-all answers with a server error that carries none of the handler's fields and
    // nothing splittable reaches the wire.
    HTTPTools.validateResponse(response);

    // Build response HEADERS from the response state at first write/flush.
    List<HPACKDynamicTable.HeaderField> respFields = new ArrayList<>();
    respFields.add(new HPACKDynamicTable.HeaderField(":status", String.valueOf(response.getStatus())));
    for (var entry : response.getHeadersMap().entrySet()) {
      String lowerKey = entry.getKey().toLowerCase(Locale.ROOT);
      if (HTTPValues.Headers.ConnectionSpecificHeaders.contains(lowerKey)) {
        logger.log(Level.DEBUG, "Stripping h1.1-only response header [{0}] on h2 emission", entry.getKey());
        continue;
      }
      for (String v : entry.getValue()) {
        respFields.add(new HPACKDynamicTable.HeaderField(lowerKey, v));
      }
    }

    // Cookies are appended after regular headers, mirroring the h1.1 preamble order. HPACKEncoder classifies
    // set-cookie as sensitive and emits it as a literal without indexing (RFC 7541 §6.2.2).
    for (var cookie : response.getCookies()) {
      respFields.add(new HPACKDynamicTable.HeaderField("set-cookie", cookie.toResponseHeader()));
    }

    // RFC 9113 §5.1 — no header block follows the server's RST_STREAM. The stream's send lock is held from the state
    // change to the enqueue and HTTP2Stream.reset() takes the same lock, so the block is either queued ahead of the
    // RST_STREAM or not sent. The wait for room in the writer queue happens under the send lock and not under the
    // stream's monitor, which the reader thread and the connection reaper take to read the stream's state.
    synchronized (stream.sendLock()) {
      try {
        stream.applyEvent(HTTP2Stream.Event.SEND_HEADERS_NO_END_STREAM);
      } catch (IllegalStateException ignored) {
        // The stream is closed, or its response side is. Nothing is encoded.
        streamReset = true;
        return OutputStream.nullOutputStream();
      }
      if (!encodeAndEnqueue(respFields, HTTP2Frame.FLAG_END_HEADERS)) {
        streamReset = true;
        return OutputStream.nullOutputStream();
      }
    }

    wroteToClient = true;
    sink = new HTTP2OutputStream(stream, writer, connectionSendWindow, peerSettings.maxFrameSize(), throughput);
    return sink;
  }

  @Override
  public void commitTrailers() {
    if (streamReset || !response.hasTrailers()) {
      return;
    }

    List<HPACKDynamicTable.HeaderField> trailerFields = new ArrayList<>();
    for (var entry : response.getTrailers().entrySet()) {
      for (String v : entry.getValue()) {
        trailerFields.add(new HPACKDynamicTable.HeaderField(entry.getKey(), v));
      }
    }
    // Same lock and order as commitHeaders: a stream reset before the trailers are sent gets no trailers, and nothing
    // is encoded.
    synchronized (stream.sendLock()) {
      try {
        stream.applyEvent(HTTP2Stream.Event.SEND_HEADERS_END_STREAM);
      } catch (IllegalStateException ignored) {
        streamReset = true;
        return;
      }
      stream.markClosing();
      encodeAndEnqueue(trailerFields, HTTP2Frame.FLAG_END_HEADERS | HTTP2Frame.FLAG_END_STREAM);
      if (stream.state() == HTTP2Stream.State.CLOSED) {
        stream.close();
      }
    }
  }

  /**
   * Encodes a header block and enqueues it as one HEADERS frame. Call this only once the block is certain to be sent:
   * the encoder adds fields to the connection's shared dynamic table, so a block that is encoded and then dropped leaves
   * the client's table out of sync for every later response (RFC 7541 §2.3.2). Encoding and enqueueing happen under the
   * encoder's monitor so blocks reach the wire in the order they were encoded.
   *
   * <p>The enqueue waits for room when the writer queue is full. The caller holds the stream's send lock for that wait
   * and must not hold the stream's monitor (see {@link HTTP2Stream#sendLock()}).
   */
  private boolean encodeAndEnqueue(List<HPACKDynamicTable.HeaderField> fields, int flags) {
    synchronized (encoder) {
      byte[] block = encoder.encode(fields);
      return writer.enqueueOrCloseWriter(new HTTP2Frame.HeadersFrame(stream.streamId(), flags, block));
    }
  }

  @Override
  public void forceFlush() {
    // No-op: HTTP/2 frames are enqueued to the writer queue as they are produced; there is no extra buffer to push.
  }

  @Override
  public void prepareTrailers() {
    // The END_STREAM flag rides the final DATA frame, so suppress it now if trailers will follow.
    if (!streamReset && sink != null && response.hasTrailers()) {
      sink.setTrailersFollow(true);
    }
  }

  @Override
  public boolean wroteToClient() {
    return wroteToClient;
  }
}
