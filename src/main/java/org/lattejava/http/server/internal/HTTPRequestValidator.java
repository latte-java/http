/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal;

import module java.base;
import module org.lattejava.http;

import java.lang.System.Logger.Level;

/**
 * Request checks that every protocol version applies the same way.
 */
public final class HTTPRequestValidator {
  private static final System.Logger logger = System.getLogger(HTTPRequestValidator.class.getName());
  // The codings the server decodes.
  private static final List<String> SUPPORTED_CONTENT_ENCODINGS = List.of(HTTPValues.ContentEncodings.Gzip, HTTPValues.ContentEncodings.Deflate);

  private HTTPRequestValidator() {
  }

  /**
   * Logs an {@code X-Forwarded-Host} header that the request ignores because its first entry is not a host with an
   * optional port. The request then takes its host from the {@code Host} header, and this entry in the log is the only
   * sign of that. It is logged at DEBUG, like a rejected request, because any client can send the header.
   *
   * @param request The request, with its headers set.
   */
  public static void logIgnoredForwardedHost(HTTPRequest request) {
    if (!logger.isLoggable(Level.DEBUG)) {
      return;
    }

    String forwardedHost = request.getHeader(HTTPValues.Headers.XForwardedHost);
    if (forwardedHost != null && HTTPTools.parseForwardedHost(forwardedHost) == null) {
      logger.log(Level.DEBUG, "Ignoring the X-Forwarded-Host header because it is not a host with an optional port. The Host header is used instead. [{0}]", forwardedHost);
    }
  }

  /**
   * Finds a content coding the server can't decode. The server decodes {@code gzip} and {@code deflate}.
   *
   * @param request The request to check.
   * @return The first content coding of the request that the server can't decode, or {@code null} if it can decode
   *     all of them.
   */
  public static String findUnsupportedContentEncoding(HTTPRequest request) {
    for (String encoding : request.getContentEncodings()) {
      if (!isSupportedContentEncoding(encoding)) {
        return encoding;
      }
    }

    return null;
  }

  /**
   * Lists the content codings the server decodes in the {@code Accept-Encoding} header of a
   * {@code 415 Unsupported Media Type} that answers a request naming a coding it can't decode (RFC 9110 §15.5.16). Any
   * other response is left alone, because §12.5.3 forbids the header on a 415 that isn't about the content coding.
   *
   * @param request  The request being answered.
   * @param response The error response, with its status set.
   */
  public static void setAcceptEncoding(HTTPRequest request, HTTPResponse response) {
    if (response.getStatus() == HTTPValues.Status.UnsupportedMediaType && findUnsupportedContentEncoding(request) != null) {
      response.setHeader(HTTPValues.Headers.AcceptEncoding, String.join(", ", SUPPORTED_CONTENT_ENCODINGS));
    }
  }

  private static boolean isSupportedContentEncoding(String encoding) {
    for (String supported : SUPPORTED_CONTENT_ENCODINGS) {
      if (supported.equalsIgnoreCase(encoding)) {
        return true;
      }
    }

    return false;
  }
}
