/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.Cookie;

/**
 * Parses the input as the value of a Cookie request header.
 */
public class CookieRequestHeaderFuzzer {
  public static void fuzzerTestOneInput(byte[] data) {
    String header = HeaderValues.toHeaderValue(data);
    if (header == null) {
      return;
    }

    for (Cookie cookie : Cookie.fromRequestHeader(header)) {
      // HTTPRequest keys its cookies by name, and the documented contract is a non-empty name and a non-null value.
      if (cookie.name == null || cookie.name.isBlank() || cookie.value == null) {
        throw new IllegalStateException("Cookie with name [" + cookie.name + "] and value [" + cookie.value + "] from [" + header + "]");
      }
    }
  }
}
