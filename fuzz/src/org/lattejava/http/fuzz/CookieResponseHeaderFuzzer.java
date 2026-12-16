/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.Cookie;

/**
 * Parses the input as the value of a Set-Cookie response header. The server doesn't call this parser, an application
 * that reads another server's response does.
 */
public class CookieResponseHeaderFuzzer {
  public static void fuzzerTestOneInput(byte[] data) {
    String header = HeaderValues.toHeaderValue(data);
    if (header == null) {
      return;
    }

    Cookie cookie = Cookie.fromResponseHeader(header);
    if (cookie != null && (cookie.name == null || cookie.name.isBlank() || cookie.value == null)) {
      throw new IllegalStateException("Cookie with name [" + cookie.name + "] and value [" + cookie.value + "] from [" + header + "]");
    }
  }
}
