/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal.h2;

import module java.base;
import module org.lattejava.http;

import java.lang.System.Logger.Level;
import java.text.MessageFormat;

import org.lattejava.http.server.internal.*;

/**
 * The per-request virtual-thread body for HTTP/2 handler invocations. Builds the output protocol, invokes the
 * application handler, and handles the three exit paths: clean completion, processing exception, and unexpected error.
 */
public class HTTP2HandlerDelegate implements Runnable {
  private static final System.Logger logger = System.getLogger(HTTP2HandlerDelegate.class.getName());

  private final HTTPServerConfiguration configuration;

  private final HTTP2Window connectionSendWindow;

  private final HPACKEncoder encoder;

  private final Set<Thread> handlerThreads;

  private final Instrumenter instrumenter;

  private final HTTP2Settings peerSettings;

  // Set when the request headers couldn't be decoded. The handler is skipped and this is answered as a response.
  private final HTTPProcessingException rejection;

  private final HTTPRequest request;

  private final HTTPResponse response;

  private final HTTP2Stream stream;

  private final HTTP2WriterThread writer;

  public HTTP2HandlerDelegate(HTTPServerConfiguration configuration, HTTP2Window connectionSendWindow,
                              HPACKEncoder encoder, Set<Thread> handlerThreads, Instrumenter instrumenter,
                              HTTP2Settings peerSettings, HTTPProcessingException rejection, HTTPRequest request,
                              HTTPResponse response, HTTP2Stream stream, HTTP2WriterThread writer) {
    this.configuration = configuration;
    this.connectionSendWindow = connectionSendWindow;
    this.encoder = encoder;
    this.handlerThreads = handlerThreads;
    this.instrumenter = instrumenter;
    this.peerSettings = peerSettings;
    this.rejection = rejection;
    this.request = request;
    this.response = response;
    this.stream = stream;
    this.writer = writer;
  }

  @Override
  public void run() {
    Thread self = Thread.currentThread();
    handlerThreads.add(self);
    // Decided before the handler runs so a handler that changes the method of a HEAD request still gets no content,
    // on the normal response and on the error response alike.
    boolean suppressBody = request.isHeadRequest();
    try {
      // Use a lazy-header output stream: HEADERS are emitted on the first write or flush so that the
      // handler can interleave request reads and response writes (required for bidi-streaming).
      // RFC 9113 §8.1 requires HEADERS to precede DATA frames — the HTTP2OutputProtocol enforces this.
      var protocol = new HTTP2OutputProtocol(response, stream, encoder, writer, connectionSendWindow, peerSettings);
      HTTPOutputStream outputStream = new HTTPOutputStream(configuration, request, response, protocol);
      // RFC 9110 §9.3.2 — a response to HEAD must not carry content. The HEADERS are emitted as a GET would produce
      // them and the stream ends with an empty DATA frame.
      outputStream.setSuppressBody(suppressBody);
      response.setOutputStream(outputStream);

      if (rejection != null) {
        throw rejection;
      }

      configuration.getHandler().handle(request, response);

      // Ensure the output is closed even if the handler did not call out.close() explicitly. This call handles the cases
      // where a Writer is used versus the OutputStream directly.
      response.close();

      try {
        stream.applyEvent(HTTP2Stream.Event.SEND_DATA_END_STREAM);
      } catch (IllegalStateException ignored) {
        // Already transitioned: the output path applied SEND_*_END_STREAM when it enqueued the final frame
        // (releasing the MAX_CONCURRENT_STREAMS slot at that instant — RFC 9113 §5.1.2), or the client reset the
        // stream between our last write and now. Either way this is not an error.
      }

      // Fallback roster cleanup. Normally the output path already released the slot when END_STREAM was enqueued;
      // registry.close() is idempotent so re-closing is harmless. This pass matters for a client END_STREAM that
      // arrived after our response closed the local half (remembered).
      if (stream.state() == HTTP2Stream.State.CLOSED) {
        stream.close();
      } else {
        // RFC 9113 §8.1 — the response is complete and the client is still sending the request. RST_STREAM(NO_ERROR)
        // tells it to stop, so an upload doesn't wait on a stream window nobody will open. The stream is remembered
        // as reset, so DATA and trailers the client already had in flight are ignored.
        writer.enqueueOrCloseWriter(new HTTP2Frame.RSTStreamFrame(stream.streamId(), HTTP2ErrorCode.NO_ERROR.value));
        stream.deregisterReset();
      }
    } catch (HTTPProcessingException e) {
      // Expected processing errors (e.g. ContentTooLargeException → 413). Send a proper HTTP error response
      // so the client receives the status code rather than a RST_STREAM(INTERNAL_ERROR).
      logger.log(Level.DEBUG, "h2 handler processing exception on stream [{0}]: [{1}]", stream.streamId(), e.getMessage());
      sendError(e.getStatus(), suppressBody);
    } catch (Throwable e) {
      // Throwable, as on HTTP/1.1: an Error from the handler must still end the stream, or the client waits on it.
      if (stream.sendWindow().isClosed()) {
        // The stream was reset by either side, and RFC 9113 §5.4.2 forbids answering a reset with another RST_STREAM.
        // A failed read or write is what a reset causes, so it isn't a server error, whether it arrives bare or wrapped
        // as HTTPRequest.getBodyBytes() wraps it. Anything else is the handler's own failure and is reported as one, so
        // that a reset doesn't hide it.
        if (causedByIO(e)) {
          logger.log(Level.DEBUG, "h2 handler on reset stream [{0}] ended with [{1}]", stream.streamId(), e.toString());
        } else {
          reportUnexpected(e);
        }
        stream.deregister();
        return;
      }

      // IO exceptions are pretty common and expected, so as on HTTP/1.1 they aren't given to the unexpected exception
      // handler.
      if (e instanceof IOException) {
        logger.log(Level.DEBUG, MessageFormat.format("h2 handler IO exception on stream [{0}]", stream.streamId()), e);
        sendError(HTTPValues.Status.InternalServerError, suppressBody);
        return;
      }

      sendError(reportUnexpected(e), suppressBody);
    } finally {
      // Clean up temporary files if instructed to do so, using the request-scoped configuration as HTTP/1.1 does.
      request.getMultiPartStreamProcessor().deleteTemporaryFiles();
      handlerThreads.remove(self);
    }
  }

  /**
   * @param e The failure that ended the handler.
   * @return True if the failure is an IO failure or wraps one.
   */
  private boolean causedByIO(Throwable e) {
    // The depth limit guards against a cause chain that loops.
    Throwable cause = e;
    for (int depth = 0; cause != null && depth < 16; depth++) {
      if (cause instanceof IOException) {
        return true;
      }

      cause = cause.getCause();
    }

    return false;
  }

  /**
   * Gives a handler's failure to the unexpected exception handler, which does the logging and picks the status, as it
   * does on HTTP/1.1.
   *
   * @param e The failure that ended the handler.
   * @return The status for the error response.
   */
  private int reportUnexpected(Throwable e) {
    logger.log(Level.DEBUG, "h2 handler exception on stream [{0}]: [{1}]", stream.streamId(), e.toString());
    var context = new ExceptionHandlerContext(request, HTTPValues.Status.InternalServerError, e);
    try {
      configuration.getUnexpectedExceptionHandler().handle(context);
    } catch (Throwable ignore) {
    }

    return context.getStatusCode();
  }

  /**
   * Answers a request whose handler failed. A response that isn't committed is replaced by an empty one with the given
   * status and none of the headers, cookies or trailers the handler set. A committed response can't be changed, and
   * neither can one that fails to be written, so the stream is reset with RST_STREAM(INTERNAL_ERROR) to tell the client
   * the response is incomplete. A response the handler had already finished is left as it is.
   *
   * @param status       The status of the error response.
   * @param suppressBody Whether the request was a HEAD request.
   */
  private void sendError(int status, boolean suppressBody) {
    if (status >= 400 && status <= 499 && instrumenter != null) {
      instrumenter.badRequest();
    }

    if (!response.isCommitted()) {
      try {
        // Drop everything the handler set, as HTTP/1.1 does. The error response has no content, so a length or an
        // encoding the handler set would be wrong (RFC 9113 §8.1.1), and a header it set for a success has no place
        // here.
        response.reset();
        response.setStatus(status);
        var errorProtocol = new HTTP2OutputProtocol(response, stream, encoder, writer, connectionSendWindow, peerSettings);
        var errorOutputStream = new HTTPOutputStream(configuration, request, response, errorProtocol);
        errorOutputStream.setSuppressBody(suppressBody);
        response.setOutputStream(errorOutputStream);
        response.close();
      } catch (Exception e) {
        logger.log(Level.DEBUG, MessageFormat.format("Failed to write error response for stream [{0}]", stream.streamId()), e);
      }
    }

    HTTP2Stream.State state = stream.state();
    if (state == HTTP2Stream.State.HALF_CLOSED_LOCAL) {
      // A complete response was sent, the error response or one the handler finished before it failed, and the client
      // is still sending the request. RFC 9113 §8.1: RST_STREAM(NO_ERROR) asks it to stop, and the client keeps the
      // response. An error code here could make it discard a response that is whole.
      writer.enqueueOrCloseWriter(new HTTP2Frame.RSTStreamFrame(stream.streamId(), HTTP2ErrorCode.NO_ERROR.value));
    } else if (state != HTTP2Stream.State.CLOSED) {
      // The response is incomplete. A closed stream gets nothing: it was reset, and RFC 9113 §5.4.2 forbids answering
      // a reset with a reset, or it ended normally, and §5.1 allows no frames on it.
      // offer with short timeout — the writer may already be dead and the queue full during connection teardown.
      // We don't want this cleanup path to block, but a silently dropped RST_STREAM is worth a debug log so that
      // backed-up writer-queue scenarios are visible.
      try {
        if (!writer.tryEnqueue(new HTTP2Frame.RSTStreamFrame(stream.streamId(), HTTP2ErrorCode.INTERNAL_ERROR.value),
            100, TimeUnit.MILLISECONDS)) {
          logger.log(Level.DEBUG, "Dropped RST_STREAM(INTERNAL_ERROR) for stream [{0}] — writer queue full or dead", stream.streamId());
        }
      } catch (InterruptedException ie) {
        Thread.currentThread().interrupt();
      }
    }

    stream.deregisterReset();
  }
}
