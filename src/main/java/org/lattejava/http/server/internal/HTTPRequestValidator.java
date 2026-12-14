/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal;

import module java.base;
import module org.lattejava.http;

/**
 * Request checks that every protocol version applies the same way.
 */
public final class HTTPRequestValidator {
  // The one list of the codings the server decodes. HTTPInputStream has a decoder for each of them.
  private static final List<String> SUPPORTED_CONTENT_ENCODINGS = List.of(HTTPValues.ContentEncodings.Gzip, HTTPValues.ContentEncodings.Deflate);

  private HTTPRequestValidator() {
  }

  /**
   * Finds a content coding the server can't decode. The server decodes {@code gzip} and {@code deflate}, and a request
   * that names any other coding is answered with a {@code 415 Unsupported Media Type} without calling the handler,
   * whether or not it has a body. The request body decoder makes the same check before it builds any decoder, for a
   * Content-Encoding that changed after the request was validated.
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
