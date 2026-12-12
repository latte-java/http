/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal.h2;

/**
 * Handles a DATA frame addressed to a specific stream. The caller is responsible for empty-DATA rate-limiting, stream-0
 * rejection, and idle/closed/half-closed-remote state checks; this handler processes only streams with a request body.
 * <p>
 * It never waits on the handler. The stream's receive window is the back-pressure (RFC 9113 §5.2): it is taken from
 * here and only reopened as the handler reads the body, so the client of a handler that is not reading runs out of
 * window, and the connection's reader thread goes on serving every other stream.
 */
public class HTTP2DataFrameHandler {
  public HTTP2Result handle(HTTP2Stream stream, HTTP2Frame.DataFrame frame) {
    HTTP2InputStream body = stream.body();
    if (body == null) {
      // DATA after END_STREAM-on-HEADERS while OPEN is impossible, but defensive: ignore per §6.1.
      return HTTP2Result.OK;
    }

    if (frame.flowControlledLength() > 0) {
      // §8.1.2.6: check that the running DATA total does not exceed the declared content-length (data bytes only;
      // padding is flow-controlled but not content).
      if (frame.data().length > 0 && !stream.incrementDataCount(frame.data().length)) {
        return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.PROTOCOL_ERROR);
      }

      if (!stream.receiveWindow().decrement(frame.flowControlledLength())) {
        // RFC 9113 §6.9.1 — the peer sent more than the stream window granted; stream error FLOW_CONTROL_ERROR.
        return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.FLOW_CONTROL_ERROR);
      }

      body.append(frame.data(), frame.flowControlledLength() - frame.data().length);
    }

    if ((frame.flags() & HTTP2Frame.FLAG_END_STREAM) != 0) {
      // §8.1.2.6: when END_STREAM arrives, verify total DATA matches declared content-length.
      if (!stream.dataLengthMatches()) {
        return new HTTP2Result.StreamError(stream.streamId(), HTTP2ErrorCode.PROTOCOL_ERROR);
      }

      body.end();
      stream.applyEvent(HTTP2Stream.Event.RECV_DATA_END_STREAM);
    }

    return HTTP2Result.OK;
  }
}
