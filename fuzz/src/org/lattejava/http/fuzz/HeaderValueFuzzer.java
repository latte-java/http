/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.util.HTTPTools;

/**
 * Parses the input as a header value with parameters, the way a Content-Type or Content-Disposition value is parsed,
 * and as an Accept-Encoding value.
 */
public class HeaderValueFuzzer {
  public static void fuzzerTestOneInput(byte[] data) {
    String header = HeaderValues.toHeaderValue(data);
    if (header == null) {
      return;
    }

    List<String> notAcceptable = new ArrayList<>();
    List<String> acceptable = HTTPTools.parseAcceptEncoding(header, notAcceptable);
    if (acceptable.contains(null) || notAcceptable.contains(null)) {
      throw new IllegalStateException("A null coding in " + acceptable + " or " + notAcceptable + " from [" + header + "]");
    }

    HTTPTools.parseHeaderValue(header);
  }
}
