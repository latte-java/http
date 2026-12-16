/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;

/**
 * Standalone h2c server for ad-hoc h2spec runs. Boot via: latte build && java -cp build/classes/main:build/classes/test
 * org.lattejava.http.tests.server.H2SpecRunner [port] Then in another shell: build/h2spec -h 127.0.0.1 -p &lt;port&gt;
 * --strict generic/1
 *
 * @author Daniel DeGroff
 */
public class H2SpecRunner {
  public static void main(String[] args) throws Exception {
    int port = args.length > 0 ? Integer.parseInt(args[0]) : 0;

    // h2spec skips the negative-window case of section 6.9.2 unless the response body is at least 5 bytes.
    // The request is read to its end first, so a case that sends an invalid frame on an unfinished request doesn't race
    // an early response.
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      res.setStatus(200);
      try (var os = res.getOutputStream()) {
        os.write("h2spec".getBytes());
      }
    };

    var listener = new HTTPListenerConfiguration(port).withSniffProtocolVersion(true);
    var server = new HTTPServer().withHandler(handler).withListener(listener);
    server.start();

    int actualPort = server.getActualPort();
    System.out.println("h2spec runner listening on port " + actualPort);
    // Print port on a recognizable line so the shell can grep it.
    System.out.println("PORT=" + actualPort);

    // Wait for SIGINT.
    Thread.currentThread().join();
  }
}
