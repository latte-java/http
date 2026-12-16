/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;

/**
 * The handler the Http11Probe conformance suite needs, and a standalone server for ad-hoc runs of single cases. Boot
 * via: latte build &amp;&amp; java -cp build/classes/main:build/classes/test
 * org.lattejava.http.tests.server.HTTP11ProbeRunner [port] Then in another shell: docker run --rm $(cat
 * build/http11probe-image.txt) --host host.docker.internal --port &lt;port&gt; --verbose --test &lt;id&gt;
 *
 * @author Daniel DeGroff
 */
public class HTTP11ProbeRunner {
  /**
   * Answers every request with a 200. The body is the request's cookies on {@code /cookie}, one {@code name=value} per
   * line, the request's headers on {@code /echo}, one {@code name: value} per line, the request body for any other
   * POST, and a fixed body for everything else.
   */
  public static void handle(HTTPRequest req, HTTPResponse res) throws IOException {
    byte[] body;
    String path = req.getPath();
    if ("/cookie".equals(path)) {
      var lines = new StringBuilder();
      req.getCookies().forEach(cookie -> lines.append(cookie.name).append('=').append(cookie.value).append('\n'));
      body = lines.toString().getBytes(StandardCharsets.UTF_8);
    } else if ("/echo".equals(path)) {
      var lines = new StringBuilder();
      req.getHeaders().forEach((name, values) -> values.forEach(value -> lines.append(name).append(": ").append(value).append('\n')));
      body = lines.toString().getBytes(StandardCharsets.UTF_8);
    } else if (req.getMethod().is(HTTPMethod.POST)) {
      body = req.getInputStream().readAllBytes();
    } else {
      body = "OK".getBytes(StandardCharsets.UTF_8);
    }

    res.setStatus(200);
    res.setContentType("text/plain");
    res.setContentLength(body.length);
    try (var os = res.getOutputStream()) {
      os.write(body);
    }
  }

  public static void main(String[] args) throws Exception {
    int port = args.length > 0 ? Integer.parseInt(args[0]) : 0;

    var server = new HTTPServer().withHandler(HTTP11ProbeRunner::handle).withListener(new HTTPListenerConfiguration(port));
    server.start();
    System.out.println("PORT=" + server.getActualPort());

    // Wait for SIGINT.
    Thread.currentThread().join();
  }
}
