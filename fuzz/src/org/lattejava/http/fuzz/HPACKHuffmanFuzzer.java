/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.server.internal.h2.HPACKHuffman;

/**
 * Decodes the input as a Huffman string, and checks that encoding the input and decoding the result gives the input
 * back.
 */
public class HPACKHuffmanFuzzer {
  public static void fuzzerTestOneInput(byte[] data) {
    try {
      byte[] decoded = HPACKHuffman.decode(data);

      // The shortest code is 5 bits, so the decoded string can't be longer than 8/5 of the input.
      if (decoded.length > data.length * 8 / 5) {
        throw new IllegalStateException("Decoded [" + decoded.length + "] bytes from [" + data.length + "] bytes of input");
      }
    } catch (IllegalArgumentException e) {
      // An invalid code or invalid padding. HPACKDecoder turns this into a COMPRESSION_ERROR.
    }

    String hex = HexFormat.of().formatHex(data);
    byte[] roundTrip;
    try {
      roundTrip = HPACKHuffman.decode(HPACKHuffman.encode(data));
    } catch (IllegalArgumentException e) {
      throw new IllegalStateException("The encoding of [" + hex + "] can't be decoded", e);
    }

    if (!Arrays.equals(roundTrip, data)) {
      throw new IllegalStateException("Encoding then decoding [" + hex + "] gave [" + HexFormat.of().formatHex(roundTrip) + "]");
    }
  }
}
