/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal;

import module org.lattejava.http;

/**
 * Request checks that every protocol version applies the same way.
 */
public final class HTTPRequestValidator {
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

  // The one list of the codings the server decodes. HTTPInputStream has a decoder for each of them.
  private static boolean isSupportedContentEncoding(String encoding) {
    return encoding.equalsIgnoreCase(HTTPValues.ContentEncodings.Gzip) || encoding.equalsIgnoreCase(HTTPValues.ContentEncodings.Deflate);
  }
}
