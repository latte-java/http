/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

/**
 * Turns fuzzer input into the strings the server passes to its header value parsers.
 */
public final class HeaderValues {
  private HeaderValues() {
  }

  /**
   * Decodes the input the way both protocols decode a field value, as UTF-8.
   *
   * @param data The fuzzer input.
   * @return The header value, or null if no request can carry it: HTTP/1.1 and HTTP/2 both reject a value that contains
   *     NUL, CR or LF.
   */
  public static String toHeaderValue(byte[] data) {
    for (byte b : data) {
      if (b == 0 || b == '\r' || b == '\n') {
        return null;
      }
    }

    return new String(data, StandardCharsets.UTF_8);
  }
}
