/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal.h2;

import module java.base;
import module org.lattejava.http;

import java.lang.System.Logger.Level;
import java.text.MessageFormat;

import org.lattejava.http.io.MultipartConfiguration;
import org.lattejava.http.io.PushbackInputStream;
import org.lattejava.http.server.HTTPContext;
import org.lattejava.http.server.Instrumenter;
import org.lattejava.http.server.internal.HTTPRequestValidator;
import org.lattejava.http.util.HTTPTools;

/**
 * Handles complete header blocks (the frame reader assembles fragments — a HeadersFrame here always carries the
 * whole block). Two entry points: a new stream's request headers, and trailers on an existing stream.
 */
public class HTTP2HeaderFrameHandler {
  private static final System.Logger logger = System.getLogger(HTTP2HeaderFrameHandler.class.getName());

  private final HTTPServerConfiguration configuration;

  private final HTTP2Window connectionSendWindow;

  private final HTTPContext context;

  private final HPACKDecoder decoder;

  private final BooleanSupplier draining;

  private final HPACKEncoder encoder;

  private final AtomicLong handledRequests;

  private final Set<Thread> handlerThreads;

  private final Instrumenter instrumenter;

  private final HTTPListenerConfiguration listener;

  private final HTTP2Settings peerSettings;

  private final Socket socket;

  private final HTTP2WriterThread writer;

  public HTTP2HeaderFrameHandler(HTTPServerConfiguration configuration, HTTP2Window connectionSendWindow,
                                 HTTPContext context, HPACKDecoder decoder, HPACKEncoder encoder,
                                 AtomicLong handledRequests, Set<Thread> handlerThreads, Instrumenter instrumenter,
                                 HTTPListenerConfiguration listener, HTTP2Settings peerSettings,
                                 Socket socket, HTTP2WriterThread writer, BooleanSupplier draining) {
    this.configuration = configuration;
    this.connectionSendWindow = connectionSendWindow;
    this.context = context;
    this.decoder = decoder;
    this.draining = draining;
    this.encoder = encoder;
    this.handledRequests = handledRequests;
    this.handlerThreads = handlerThreads;
    this.instrumenter = instrumenter;
    this.listener = listener;
    this.peerSettings = peerSettings;
    this.socket = socket;
    this.writer = writer;
  }

  public HTTP2Result handleNewStream(HTTP2Stream stream, HTTP2Frame.HeadersFrame f) {
    if (draining.getAsBoolean()) {
      // The stream must not be registered at all while draining, so this refusal precedes stream.open(). Its ID is
      // still recorded as seen: the peer may already have sent the rest of the request (DATA, trailers), and RFC 9113
      // §6.8 has those frames ignored. Left unrecorded, the ID would still read as idle and the first of them would be
      // a connection error that takes the in-flight streams down with it.
      stream.refuse();
      HTTP2Result result = handleIgnoredStream(f);
      if (!(result instanceof HTTP2Result.Ok)) {
        return result;
      }
      logger.log(Level.DEBUG, "Refusing stream [{0}] — connection is draining", stream.streamId());
      return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.REFUSED_STREAM);
    }

    boolean opened = stream.open();

    List<HPACKDynamicTable.HeaderField> fields;
    try {
      fields = decoder.decode(f.data());
    } catch (HTTP2FrameReader.HeaderListSizeException e) {
      // RFC 9113 §10.5.1 — decoding stopped early, so the dynamic table is out of sync and the connection must close.
      logger.log(Level.DEBUG, "Decoded header list too large on stream [{0}]: [{1}]", stream.streamId(), e.getMessage());
      return new HTTP2Result.ConnectionError(HTTP2ErrorCode.ENHANCE_YOUR_CALM);
    } catch (IOException e) {
      // RFC 7541 §2.1 / RFC 9113 §4.3 — HPACK decode failure is a connection error, refused stream or not.
      logger.log(Level.DEBUG, "HPACK decode failed on stream [{0}]: [{1}]", stream.streamId(), e.getMessage());
      return new HTTP2Result.ConnectionError(HTTP2ErrorCode.COMPRESSION_ERROR);
    }

    if (!opened) {
      // Refused at the MAX_CONCURRENT_STREAMS cap, or because a server shutdown sealed the roster. The block was still
      // HPACK-decoded above — RFC 9113 §4.3 requires processing every header block to keep the shared dynamic table
      // synchronized — but the fields are discarded.
      logger.log(Level.DEBUG, "Refusing stream [{0}] — MAX_CONCURRENT_STREAMS cap reached or the connection is closing", stream.streamId());
      // A request that hasn't ended may already have its trailers in flight, and RFC 9113 §5.1 has those ignored. One
      // that ended with this frame owes nothing more, so another HEADERS on its ID stays a reused stream ID.
      if ((f.flags() & HTTP2Frame.FLAG_END_STREAM) == 0) {
        stream.rememberReset();
      }
      return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.REFUSED_STREAM);
    }

    // RFC 9113 §5.3.1 — a stream cannot depend on itself. Checked after the HPACK decode so the dynamic table stays
    // synchronized even though the request is rejected.
    if (f.priorityDependency() == stream.streamId()) {
      stream.deregisterReset();
      return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.PROTOCOL_ERROR);
    }

    if (!HTTP2Tools.validateHeaders(fields, false)) {
      stream.deregisterReset();
      return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.PROTOCOL_ERROR);
    }

    // A request can be well formed in the RFC 9113 §8.1.1 sense and still be one the server won't hand to the handler.
    // Its stream is not reset. The handler thread answers it with an error response and skips the handler:
    // - A header value the request can't decode (e.g. an unknown charset) gets a 400.
    // - A Content-Encoding the server can't decode gets a 415, whether or not a body follows. The check is shared with
    //   HTTP/1.1, where the 400 also comes first.
    // A malformed content-length is still a stream error: it is checked below and resets the stream either way.
    HTTPRequest request = new HTTPRequest(context, configuration.getContextPath(),
        listener.getCertificate() != null ? "https" : "http", listener.getPort(),
        socket.getInetAddress().getHostAddress());
    HTTPProcessingException rejection = HTTP2Tools.populateRequest(request, fields);
    if (rejection == null) {
      String unsupportedContentEncoding = HTTPRequestValidator.findUnsupportedContentEncoding(request);
      if (unsupportedContentEncoding != null) {
        logger.log(Level.DEBUG, "Rejecting the request on stream [{0}]. The Content-Encoding header contains an unsupported value [{1}]", stream.streamId(), unsupportedContentEncoding);
        rejection = new UnsupportedContentEncodingException(unsupportedContentEncoding);
      }
    }
    stream.setRequest(request);

    // §8.1.2.6: track declared content-length for DATA frame validation.
    for (var field : fields) {
      if (field.name().equals("content-length")) {
        try {
          stream.setDeclaredContentLength(HTTPTools.parseContentLength(field.value()));
        } catch (NumberFormatException e) {
          // RFC 9113 §8.1.2.6 — a content-length that isn't all digits (signed, negative, or unparseable) is a stream
          // error of type PROTOCOL_ERROR.
          logger.log(Level.DEBUG, "Malformed content-length [{0}] on stream [{1}]", field.value(), stream.streamId());
          stream.deregisterReset();
          return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.PROTOCOL_ERROR);
        }
        break;
      }
    }

    try {
      if ((f.flags() & HTTP2Frame.FLAG_END_STREAM) != 0) {
        stream.applyEvent(HTTP2Stream.Event.RECV_HEADERS_END_STREAM);
      } else {
        stream.applyEvent(HTTP2Stream.Event.RECV_HEADERS_NO_END_STREAM);
      }
    } catch (IllegalStateException e) {
      // RFC 9113 §8.1 — HEADERS received in a state where the stream cannot accept them is a stream error.
      stream.deregisterReset();
      return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.STREAM_CLOSED);
    }

    // Apply the server's MultipartConfiguration as a deep copy so the handler may mutate it per-request without
    // affecting the shared server-level config. Matches HTTP1Connection.java behavior.
    request.getMultiPartStreamProcessor().setMultipartConfiguration(new MultipartConfiguration(configuration.getMultipartConfiguration()));

    if ((f.flags() & HTTP2Frame.FLAG_END_STREAM) != 0) {
      // No body will follow. Skip the per-stream pipe, HTTP2InputStream, PushbackInputStream, and HTTPInputStream
      // allocations entirely — the handler sees a zero-allocation empty stream. Any DATA frame that arrives after
      // END_STREAM-on-HEADERS is a client protocol violation; the data handler handles a missing pipe by ignoring per §6.1.
      request.setInputStream(EmptyHTTPInputStream.INSTANCE);
    } else {
      ArrayBlockingQueue<byte[]> pipe = new ArrayBlockingQueue<>(HTTP2Stream.BODY_PIPE_CAPACITY);
      stream.setPipe(pipe);
      HTTP2InputStream inputStream = new HTTP2InputStream(pipe);
      long maximumContentLength = HTTPTools.getMaxRequestBodySize(request.getContentType(), configuration.getMaxRequestBodySize());
      // Nothing is pushed back on an HTTP/2 stream. The wrapper only satisfies the HTTPInputStream constructor, and it
      // has no instrumenter because the connection counted these bytes when it read the frames.
      request.setInputStream(new HTTPInputStream(configuration, request,
          new PushbackInputStream(inputStream, null), maximumContentLength));
    }

    // One accepted request per stream handed to the handler. Counted before the handler starts so the count is never
    // behind a response the client has already seen.
    if (instrumenter != null) {
      instrumenter.acceptedRequest();
    }

    HTTPResponse response = new HTTPResponse();
    Thread.ofVirtual().name("h2-handler-" + stream.streamId()).start(new HTTP2HandlerDelegate(configuration,
        connectionSendWindow, encoder, handlerThreads, instrumenter, peerSettings, rejection, request, response, stream,
        writer));
    handledRequests.incrementAndGet();
    return HTTP2Result.OK;
  }

  /**
   * Decodes and discards a header block on a stream whose frames are ignored: one refused while the connection drains,
   * or one the server reset. RFC 9113 §4.3 requires decoding every header block to keep the HPACK dynamic table
   * synchronized, even when the block is discarded.
   */
  public HTTP2Result handleIgnoredStream(HTTP2Frame.HeadersFrame f) {
    try {
      decoder.decode(f.data());
    } catch (HTTP2FrameReader.HeaderListSizeException e) {
      return new HTTP2Result.ConnectionError(HTTP2ErrorCode.ENHANCE_YOUR_CALM);
    } catch (IOException e) {
      return new HTTP2Result.ConnectionError(HTTP2ErrorCode.COMPRESSION_ERROR);
    }
    return HTTP2Result.OK;
  }

  public HTTP2Result handleTrailers(HTTP2Stream stream, HTTP2Frame.HeadersFrame f) {
    List<HPACKDynamicTable.HeaderField> fields;
    try {
      fields = decoder.decode(f.data());
    } catch (HTTP2FrameReader.HeaderListSizeException e) {
      // RFC 9113 §10.5.1 — decoding stopped early, so the dynamic table is out of sync and the connection must close.
      logger.log(Level.DEBUG, "Decoded header list too large on stream [{0}]: [{1}]", stream.streamId(), e.getMessage());
      return new HTTP2Result.ConnectionError(HTTP2ErrorCode.ENHANCE_YOUR_CALM);
    } catch (IOException e) {
      // RFC 7541 §2.1 / RFC 9113 §4.3 — HPACK decode failure is a connection error.
      logger.log(Level.DEBUG, "HPACK decode failed on stream [{0}]: [{1}]", stream.streamId(), e.getMessage());
      return new HTTP2Result.ConnectionError(HTTP2ErrorCode.COMPRESSION_ERROR);
    }

    if (!HTTP2Tools.validateHeaders(fields, true)) {
      return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.PROTOCOL_ERROR);
    }

    // RFC 9113 §5.3.1 — a stream cannot depend on itself, trailers included.
    if (f.priorityDependency() == stream.streamId()) {
      return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.PROTOCOL_ERROR);
    }

    // RFC 9113 §8.1.1 — a request whose content-length doesn't equal the total DATA length is malformed, whichever
    // frame ends the stream.
    if (!stream.dataLengthMatches()) {
      return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.PROTOCOL_ERROR);
    }

    // Deliver trailers to the same HTTPRequest the handler is processing, then signal EOF on the body pipe so the
    // handler unblocks from any pending read. Trailers MUST be set before the EOF sentinel so the handler that
    // reads-then-getTrailer sees a populated trailer map.
    HTTPRequest request = stream.request();
    if (request != null) {
      for (var field : fields) {
        request.addTrailer(field.name(), field.value());
      }
    }

    // The handler has the same time to make room for the end of the body as it has for a DATA frame.
    long timeoutMs = configuration.getHTTP2Configuration().getHandlerReadTimeout().toMillis();
    if (!stream.offerBody(HTTP2InputStream.eofSentinel(), timeoutMs)) {
      logger.log(Level.DEBUG, "h2 handler on stream [{0}] did not consume body within [{1}ms]; sending RST_STREAM(CANCEL)", stream.streamId(), timeoutMs);
      return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.CANCEL);
    }

    try {
      stream.applyEvent(HTTP2Stream.Event.RECV_HEADERS_END_STREAM);
    } catch (IllegalStateException e) {
      // Race with concurrent RST_STREAM — stream is already closed; trailers harmless. Log so unexpected
      // state-machine transitions in future refactors are visible.
      logger.log(Level.DEBUG, MessageFormat.format("Trailers HEADERS ignored on stream [{0}] in state [{1}]", stream.streamId(), stream.state()), e);
    }
    return HTTP2Result.OK;
  }

  /**
   * Carries the 415 for a request whose Content-Encoding names a coding the server can't decode. The stream's handler
   * thread turns it into the error response, so it never reaches the handler or any other code outside the server.
   */
  private static class UnsupportedContentEncodingException extends HTTPProcessingException {
    private UnsupportedContentEncodingException(String contentEncoding) {
      super(HTTPValues.Status.UnsupportedMediaType, "Unsupported Media Type", "The Content-Encoding [" + contentEncoding + "] is not supported.");
    }
  }
}
