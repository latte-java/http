/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http;

/**
 * Thrown when a request is malformed in a way that is the client's fault, such as a {@code Content-Type} header with an
 * unknown charset. HTTP/1.1 answers with a {@code 400 Bad Request}.
 *
 * @author Daniel DeGroff
 */
public class BadRequestException extends HTTPProcessingException {
  public BadRequestException(String detailedMessage) {
    super(400, "Bad Request", detailedMessage);
  }
}
