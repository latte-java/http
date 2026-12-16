/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.server.HTTPContext;
import org.lattejava.http.server.HTTPRequest;
import org.lattejava.http.server.internal.h2.HPACKDecoder;
import org.lattejava.http.server.internal.h2.HPACKDynamicTable;
import org.lattejava.http.server.internal.h2.HTTP2Tools;

/**
 * Decodes a sequence of header blocks with one decoder, so that later blocks read the dynamic table that earlier ones
 * built, and applies each decoded block to a request the way the connection does. The input is a list of blocks, each
 * one a length byte followed by that many bytes.
 */
public class HPACKStatefulFuzzer {
  private static final int HEADER_TABLE_SIZE = 4096;

  public static void fuzzerTestOneInput(byte[] data) {
    var table = new HPACKDynamicTable(HEADER_TABLE_SIZE);
    var decoder = new HPACKDecoder(table, 128 * 1024);

    int index = 0;
    while (index < data.length) {
      int length = Math.min(data[index++] & 0xFF, data.length - index);
      byte[] block = Arrays.copyOfRange(data, index, index + length);
      index += length;

      List<HPACKDynamicTable.HeaderField> fields;
      try {
        fields = decoder.decode(block);
      } catch (IOException e) {
        // A malformed or oversized block ends the connection, so no later block is decoded.
        return;
      }

      // RFC 7541 section 4.1: the table never holds more than its maximum size, and the peer can't raise the maximum
      // past the advertised SETTINGS_HEADER_TABLE_SIZE.
      if (table.maxSize() > HEADER_TABLE_SIZE || table.size() > table.maxSize()) {
        throw new IllegalStateException("Dynamic table size [" + table.size() + "] maximum [" + table.maxSize() + "] advertised [" + HEADER_TABLE_SIZE + "]");
      }

      // A header list that fails validation is answered with RST_STREAM and never reaches a request.
      if (HTTP2Tools.validateHeaders(fields, false)) {
        HTTP2Tools.populateRequest(new HTTPRequest((HTTPContext) null, "", "http", 8080, "127.0.0.1"), fields);
      }
    }
  }
}
