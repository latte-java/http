/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.server.internal.h2.HPACKDecoder;
import org.lattejava.http.server.internal.h2.HPACKDynamicTable;

/**
 * Decodes one header block with a new dynamic table, as the first HEADERS frame of a connection is decoded.
 */
public class HPACKDecoderFuzzer {
  public static void fuzzerTestOneInput(byte[] data) {
    var decoder = new HPACKDecoder(new HPACKDynamicTable(4096), 128 * 1024);
    try {
      decoder.decode(data);
    } catch (IOException e) {
      // A malformed or oversized block. The connection answers with GOAWAY(COMPRESSION_ERROR) or
      // GOAWAY(ENHANCE_YOUR_CALM).
    }
  }
}
