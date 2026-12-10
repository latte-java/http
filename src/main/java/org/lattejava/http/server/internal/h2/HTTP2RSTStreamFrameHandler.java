/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal.h2;

import module java.base;

import java.lang.System.Logger.Level;

/**
 * Handles an RST_STREAM frame addressed to a specific stream. The caller is responsible for rate-limit and idle/closed
 * state checks; this handler processes only streams in states where RST_STREAM has an effect.
 */
public class HTTP2RSTStreamFrameHandler {
  private static final System.Logger logger = System.getLogger(HTTP2RSTStreamFrameHandler.class.getName());

  public HTTP2Result handle(HTTP2Stream stream, HTTP2Frame.RSTStreamFrame f) {
    try {
      stream.applyEvent(HTTP2Stream.Event.RECV_RST_STREAM);
    } catch (IllegalStateException ignored) {
      // Stream already CLOSED — handler completed and sent END_STREAM before this RST arrived (common in
      // rapid-reset patterns). The RST is now harmless; cleanup below is still safe to run.
      logger.log(Level.DEBUG, "RST_STREAM on already-closed stream [{0}] — ignoring", stream.streamId());
    }
    stream.close();
    // Wake a handler parked waiting for send credit; its write fails because the stream is gone.
    stream.sendWindow().close();
    // A handler reading the body must see the reset, not a clean end of body. A body that already ended is unaffected
    // when the handler has read it; one it has not read yet is dropped with the rest of the stream.
    stream.abortBody();
    return HTTP2Result.OK;
  }
}
