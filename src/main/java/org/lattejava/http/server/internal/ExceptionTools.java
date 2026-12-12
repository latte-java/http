/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal;

/**
 * Tools for the failures that end a request, shared by the HTTP/1.1 and HTTP/2 connections so that both look through
 * wrapping exceptions the same way.
 */
public final class ExceptionTools {
  private ExceptionTools() {
  }

  /**
   * @param e    The failure that ended the request.
   * @param type The type of failure to look for.
   * @return True if the failure is of the given type or wraps one.
   */
  public static boolean causedBy(Throwable e, Class<? extends Throwable> type) {
    // The depth limit guards against a cause chain that loops.
    Throwable cause = e;
    for (int depth = 0; cause != null && depth < 16; depth++) {
      if (type.isInstance(cause)) {
        return true;
      }

      cause = cause.getCause();
    }

    return false;
  }
}
