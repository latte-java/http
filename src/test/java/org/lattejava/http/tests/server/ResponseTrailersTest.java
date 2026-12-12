/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import static org.testng.Assert.*;

public class ResponseTrailersTest extends BaseSocketTest {
  @Test
  public void trailers_emitted_when_te_signaled() throws Exception {
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      res.setTrailer("X-Checksum", "abc");
      var os = res.getOutputStream();
      os.write("hello".getBytes());
      os.close();
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        TE: trailers\r
        \r
        """)
        .withHandler(handler)
        .expectResponseSubstring("trailer: x-checksum")
        .expectResponseSubstring("0\r\nx-checksum: abc\r\n\r\n");
  }

  @Test
  public void trailers_dropped_without_te_trailers() throws Exception {
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      res.setTrailer("X-Checksum", "abc");
      var os = res.getOutputStream();
      os.write("hello".getBytes());
      os.close();
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        \r
        """)
        .withHandler(handler)
        .expectResponseDoesNotContain("x-checksum")
        .expectResponseSubstring("0\r\n\r\n");
  }

  @Test
  public void trailers_cleared_by_reset() throws Exception {
    // Use case: A handler that sets a trailer and then resets the response starts over without it, so the response it
    // writes afterward carries no trailer.
    HTTPHandler handler = (req, res) -> {
      res.setTrailer("X-Checksum", "abc");
      res.reset();
      res.setStatus(200);
      var os = res.getOutputStream();
      os.write("hello".getBytes());
      os.close();
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        TE: trailers\r
        \r
        """)
        .withHandler(handler)
        .expectResponseDoesNotContain("x-checksum")
        .expectResponseSubstring("0\r\n\r\n");
  }

  @Test
  public void trailer_with_crlf_rejected() throws Exception {
    // Use case: A handler that tries to set a trailer value containing CRLF gets an IllegalArgumentException, and the
    // response carries only the valid trailers with nothing injected.
    var rejected = new AtomicBoolean(false);
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      try {
        res.setTrailer("X-Injected", "a\r\nInjected: yes");
      } catch (IllegalArgumentException e) {
        rejected.set(true);
      }
      res.setTrailer("X-Checksum", "abc");
      var os = res.getOutputStream();
      os.write("hello".getBytes());
      os.close();
    };

    withRequest("""
        GET / HTTP/1.1\r
        Host: cyberdyne-systems.com\r
        TE: trailers\r
        \r
        """)
        .withHandler(handler)
        .expectResponseDoesNotContain("injected")
        .expectResponseSubstring("0\r\nx-checksum: abc\r\n\r\n");
    assertTrue(rejected.get());
  }
}
