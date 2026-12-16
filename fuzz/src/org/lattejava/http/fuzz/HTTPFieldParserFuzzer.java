/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.ParseException;
import org.lattejava.http.util.FieldConsumer;
import org.lattejava.http.util.HTTPFieldParser;

/**
 * Parses the input as a field block in one feed and in short feeds, and checks that both give the same fields.
 */
public class HTTPFieldParserFuzzer {
  public static void fuzzerTestOneInput(byte[] data) {
    List<String> whole = parse(data, data.length);
    List<String> split = parse(data, 1 + data.length % 13);
    if (!whole.equals(split)) {
      throw new IllegalStateException("One feed gave " + whole + " and short feeds gave " + split);
    }
  }

  private static List<String> parse(byte[] data, int feedSize) {
    List<String> result = new ArrayList<>();
    FieldConsumer consumer = new FieldConsumer() {
      @Override
      public void emptyField(String name) {
        result.add("empty[" + name + "]");
      }

      @Override
      public void field(String name, String value) {
        result.add("field[" + name + "][" + value + "]");
      }
    };

    var parser = new HTTPFieldParser();
    int index = 0;
    try {
      while (index < data.length && !parser.isComplete()) {
        index += parser.feed(data, index, Math.min(Math.max(1, feedSize), data.length - index), consumer);
      }
    } catch (ParseException e) {
      // An invalid field line, which every caller turns into a 400.
      result.add("rejected");
      return result;
    }

    result.add("complete [" + parser.isComplete() + "] consumed [" + index + "]");
    return result;
  }
}
