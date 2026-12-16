/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.server.internal.h2.HPACKHuffman;

import static org.testng.Assert.*;

public class HPACKHuffmanTest {
  // The code lengths in bits that RFC 7541 Appendix B gives byte values 0 to 255, sixteen to a row.
  private static final int[] CODE_LENGTHS = {
      13, 23, 28, 28, 28, 28, 28, 28, 28, 24, 30, 28, 28, 30, 28, 28,
      28, 28, 28, 28, 28, 28, 30, 28, 28, 28, 28, 28, 28, 28, 28, 28,
      6, 10, 10, 12, 13, 6, 8, 11, 10, 10, 8, 11, 8, 6, 6, 6,
      5, 5, 5, 6, 6, 6, 6, 6, 6, 6, 7, 8, 15, 6, 12, 10,
      13, 6, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7, 7,
      7, 7, 7, 7, 7, 7, 7, 7, 8, 7, 8, 13, 19, 13, 14, 6,
      15, 5, 6, 5, 6, 5, 6, 6, 6, 5, 7, 7, 6, 6, 6, 5,
      6, 7, 6, 5, 5, 6, 7, 7, 7, 7, 7, 15, 11, 14, 13, 28,
      20, 22, 20, 20, 22, 22, 22, 23, 22, 23, 23, 23, 23, 23, 24, 23,
      24, 24, 22, 23, 24, 23, 23, 23, 23, 21, 22, 23, 22, 23, 23, 24,
      22, 21, 20, 22, 22, 23, 23, 21, 23, 22, 22, 24, 21, 22, 23, 23,
      21, 21, 22, 21, 23, 22, 23, 23, 20, 22, 22, 22, 23, 22, 22, 23,
      26, 26, 20, 19, 22, 23, 22, 25, 26, 26, 26, 27, 27, 26, 24, 25,
      19, 21, 26, 27, 27, 26, 27, 24, 21, 21, 26, 26, 28, 27, 27, 27,
      20, 24, 20, 21, 22, 21, 21, 23, 22, 22, 25, 25, 24, 24, 26, 23,
      26, 27, 26, 26, 27, 27, 27, 27, 27, 28, 27, 27, 27, 27, 27, 26
  };

  // RFC 7541 Appendix C.4.1: "www.example.com" Huffman-encoded
  @Test
  public void encode_decode_www_example_com() {
    String s = "www.example.com";
    byte[] encoded = HPACKHuffman.encode(s.getBytes());
    // Expected hex per RFC: f1e3 c2e5 f23a 6ba0 ab90 f4ff
    byte[] expected = hex("f1e3c2e5f23a6ba0ab90f4ff");
    assertEquals(encoded, expected);
    byte[] decoded = HPACKHuffman.decode(encoded);
    assertEquals(new String(decoded), s);
  }

  // RFC 7541 Appendix C.4.3: "custom-key"
  @Test
  public void encode_decode_custom_key() {
    String s = "custom-key";
    byte[] encoded = HPACKHuffman.encode(s.getBytes());
    byte[] expected = hex("25a849e95ba97d7f"); // per RFC
    assertEquals(encoded, expected);
    assertEquals(new String(HPACKHuffman.decode(encoded)), s);
  }

  // RFC 7541 Appendix C.4.3: "custom-value"
  @Test
  public void encode_decode_custom_value() {
    String s = "custom-value";
    byte[] encoded = HPACKHuffman.encode(s.getBytes());
    byte[] expected = hex("25a849e95bb8e8b4bf"); // per RFC
    assertEquals(encoded, expected);
    assertEquals(new String(HPACKHuffman.decode(encoded)), s);
  }

  @DataProvider
  public Object[][] highSymbols() {
    // The encodings were worked out from the RFC 7541 Appendix B rows for symbols 249 and 255, after one short code.
    return new Object[][]{
        {"3fffffff7f", "6ff9"},
        {"3fffffdd", "6fff"},
    };
  }

  @Test(dataProvider = "highSymbols")
  public void decode_high_symbols(String encoded, String decoded) {
    // Use case: The RFC's encoding of a string that holds one of the two longest-coded byte values decodes to that
    // string, and the string encodes back to the same bytes.
    assertEquals(HPACKHuffman.decode(hex(encoded)), hex(decoded));
    assertEquals(HPACKHuffman.encode(hex(decoded)), hex(encoded));
  }

  @Test
  public void decode_rejects_the_eos_symbol() {
    // Use case: A string that holds the whole EOS code is a decoding error, as RFC 7541 section 5.2 requires.
    var e = expectThrows(IllegalArgumentException.class, () -> HPACKHuffman.decode(hex("ffffffff")));
    assertEquals(e.getMessage(), "Invalid Huffman encoding");
  }

  @Test
  public void empty_round_trip() {
    byte[] encoded = HPACKHuffman.encode(new byte[0]);
    assertEquals(encoded.length, 0);
    assertEquals(HPACKHuffman.decode(encoded).length, 0);
  }

  @Test
  public void encoding_of_every_byte_value_matches_the_rfc_table() {
    // Use case: Every byte value encodes to the code RFC 7541 Appendix B gives it. The expected codes are rebuilt here
    // from the RFC's code lengths, which is all a canonical code needs, so a wrong code or length in the table fails.
    // Shorter codes come first, and within one length the codes follow the byte values.
    List<Integer> order = IntStream.range(0, 256).boxed().sorted(Comparator.comparingInt(b -> CODE_LENGTHS[b])).toList();
    long[] codes = new long[256];
    long code = 0;
    int length = CODE_LENGTHS[order.getFirst()];
    for (int b : order) {
      code <<= CODE_LENGTHS[b] - length;
      length = CODE_LENGTHS[b];
      codes[b] = code++;
    }

    // The byte values use every code but one, which is the EOS: thirty ones.
    assertEquals(length, 30);
    assertEquals(code, 0x3FFFFFFFL);

    // Each value is encoded twice in a row, so that a code with the wrong length can't hide in the padding.
    for (int b = 0; b < 256; b++) {
      int bits = 2 * CODE_LENGTHS[b];
      int padding = (8 - bits % 8) % 8;
      long expected = (((codes[b] << CODE_LENGTHS[b]) | codes[b]) << padding) | ((1L << padding) - 1);
      byte[] expectedBytes = new byte[(bits + padding) / 8];
      for (int i = expectedBytes.length - 1; i >= 0; i--) {
        expectedBytes[i] = (byte) expected;
        expected >>>= 8;
      }

      assertEquals(HPACKHuffman.encode(new byte[]{(byte) b, (byte) b}), expectedBytes, "Byte value [" + b + "]");
    }
  }

  @Test
  public void round_trip_every_byte_value() {
    // Use case: Every byte value survives encoding and decoding, alone and in one string with all the others.
    for (int b = 0; b < 256; b++) {
      byte[] input = {(byte) b};
      assertEquals(HPACKHuffman.decode(HPACKHuffman.encode(input)), input, "Byte value [" + b + "]");
    }

    byte[] all = new byte[256];
    for (int b = 0; b < 256; b++) {
      all[b] = (byte) b;
    }
    assertEquals(HPACKHuffman.decode(HPACKHuffman.encode(all)), all);
  }

  @Test
  public void round_trip_all_ascii_printable() {
    StringBuilder sb = new StringBuilder();
    for (int c = 32; c < 127; c++) {
      sb.append((char) c);
    }
    byte[] input = sb.toString().getBytes();
    byte[] decoded = HPACKHuffman.decode(HPACKHuffman.encode(input));
    assertEquals(new String(decoded), sb.toString(), "Round-trip should preserve all printable ASCII");
  }

  private static byte[] hex(String s) {
    int len = s.length();
    byte[] data = new byte[len / 2];
    for (int i = 0; i < len; i += 2) {
      data[i / 2] = (byte) ((Character.digit(s.charAt(i), 16) << 4) + Character.digit(s.charAt(i + 1), 16));
    }
    return data;
  }
}
