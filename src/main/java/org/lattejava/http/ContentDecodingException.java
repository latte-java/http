/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http;

/**
 * Thrown when a request body can't be decoded with its declared {@code Content-Encoding}, for example a body labeled
 * {@code gzip} that isn't valid gzip data. The client sent bad data, so the server responds with 400.
 */
public class ContentDecodingException extends HTTPProcessingException {
  public ContentDecodingException(String detailedMessage, Throwable cause) {
    super(400, "Bad Request", detailedMessage);
    initCause(cause);
  }
}
