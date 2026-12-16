/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.server.HTTPContext;
import org.lattejava.http.server.HTTPRequest;
import org.lattejava.http.util.HTTPTools;

/**
 * Parses the input as URL-encoded form data, and as a request target with a query string.
 */
public class EncodedDataFuzzer {
  public static void fuzzerTestOneInput(byte[] data) {
    // A form body is any bytes the client sends, decoded with the charset of the Content-Type
    Map<String, List<String>> form = new HashMap<>();
    HTTPTools.parseEncodedData(data, 0, data.length, form);
    check(form, data.length);
    HTTPTools.parseEncodedData(data, 0, data.length, StandardCharsets.ISO_8859_1, new HashMap<>());
    HTTPTools.parseEncodedData(data, 0, data.length, StandardCharsets.UTF_16, new HashMap<>());

    // An HTTP/2 :path is any string without NUL, CR or LF, and an HTTP/1.1 request target is a subset of that
    String path = HeaderValues.toHeaderValue(data);
    if (path != null) {
      var request = new HTTPRequest((HTTPContext) null, "", "http", 8080, "127.0.0.1");
      request.setPath(path);
      request.getParameters();
    }
  }

  private static void check(Map<String, List<String>> parameters, int inputLength) {
    // Decoding never makes a name or a value longer, so everything decoded fits in the input
    long size = 0;
    for (var entry : parameters.entrySet()) {
      if (entry.getKey() == null || entry.getValue().contains(null)) {
        throw new IllegalStateException("A null name or value in " + parameters);
      }

      for (String value : entry.getValue()) {
        size += entry.getKey().length() + value.length();
      }
    }

    if (size > inputLength) {
      throw new IllegalStateException("Decoded [" + size + "] characters from [" + inputLength + "] bytes of input");
    }
  }
}
