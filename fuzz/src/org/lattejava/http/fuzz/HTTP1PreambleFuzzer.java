/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.HTTPProcessingException;
import org.lattejava.http.ParseException;
import org.lattejava.http.io.PushbackInputStream;
import org.lattejava.http.server.HTTPContext;
import org.lattejava.http.server.HTTPRequest;
import org.lattejava.http.server.io.ConnectionClosedException;
import org.lattejava.http.util.HTTPTools;

/**
 * Parses the input as an HTTP/1.1 request line and headers, then reads the values a handler reads from the request.
 * The input is parsed from one read and from short reads, and both must give the same request and leave the same bytes
 * for the body. The validation is package-private, so it is called by reflection.
 */
public class HTTP1PreambleFuzzer {
  private static final Method VALIDATE_PREAMBLE;

  static {
    try {
      VALIDATE_PREAMBLE = Class.forName("org.lattejava.http.server.internal.h1.HTTP1Validator").getDeclaredMethod("validatePreamble", HTTPRequest.class);
      VALIDATE_PREAMBLE.setAccessible(true);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  public static void fuzzerTestOneInput(byte[] data) {
    String whole = parse(data, data.length);
    String split = parse(data, 1 + data.length % 13);
    if (!whole.equals(split)) {
      throw new IllegalStateException("One read gave [" + whole + "] and short reads gave [" + split + "]");
    }
  }

  private static String parse(byte[] data, int readSize) {
    var request = new HTTPRequest((HTTPContext) null, "", "http", 8080, "127.0.0.1");
    var input = new PushbackInputStream(new ShortReadInputStream(data, readSize), null);
    try {
      HTTPTools.parseRequestPreamble(input, 128 * 1024, request, new byte[16 * 1024], () -> {
      });
    } catch (ParseException e) {
      // Caught on its own so that this compiles whichever exception it extends.
      return e.getClass().getName();
    } catch (HTTPProcessingException e) {
      // An invalid request line or header, answered with the exception's status (400 for a ParseException).
      return e.getClass().getName();
    } catch (ConnectionClosedException e) {
      // The input ended before the end of the headers.
      return e.getClass().getName();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }

    // The connection validates the request before the handler sees it, and answers an invalid one with this status
    Object status;
    try {
      status = VALIDATE_PREAMBLE.invoke(null, request);
    } catch (InvocationTargetException e) {
      throw new IllegalStateException("The preamble validation failed", e.getCause());
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }

    if (status != null) {
      return "status " + status;
    }

    // Values that are decoded from the headers when a handler asks for them
    request.acceptsTrailers();
    request.getAcceptEncodings();
    request.getCharacterEncoding();
    request.getContentEncodings();
    request.getHost();
    request.getIPAddress();
    request.getLocales();
    request.getPort();
    request.hasBody();
    request.isIdentityEncodingAcceptable();
    request.isKeepAlive();

    try {
      request.getReconstructedURL();
    } catch (IllegalArgumentException e) {
      // Documented: the X-Forwarded-Proto header names a scheme other than http or https.
    }

    byte[] rest;
    try {
      rest = input.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }

    List<String> cookies = new ArrayList<>();
    for (var cookie : request.getCookies()) {
      cookies.add(cookie.toRequestHeader());
    }

    return request.getMethod() + " " + request.getPath() + " " + request.getQueryString() + " " + request.getProtocol() + " " +
        request.getHeaders() + " " + request.getURLParameters() + " " + cookies + " " + HexFormat.of().formatHex(rest);
  }
}
