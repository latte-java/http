/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.util;

/**
 * Receives one parsed HTTP field (header, trailer, or multipart part header) from {@link HTTPFieldParser}. The parser
 * stays policy-neutral; each caller's lowercasing, trimming, and filtering live in its consumer.
 *
 * @author Brian Pontarelli
 */
@FunctionalInterface
public interface FieldConsumer {
  /**
   * Reports a field whose value is empty or nothing but whitespace. Such a field is not passed to {@link #field}. The
   * default does nothing, so the field is dropped.
   *
   * @param name The field name, exactly as received (not lowercased).
   */
  default void emptyField(String name) {
  }

  /**
   * Accepts a completed field.
   *
   * @param name  The field name, exactly as received (not lowercased).
   * @param value The field value, with optional leading whitespace after the colon already stripped.
   */
  void field(String name, String value);
}
