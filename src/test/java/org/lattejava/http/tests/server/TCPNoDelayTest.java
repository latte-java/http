/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import static org.testng.Assert.*;

/**
 * Verifies that accepted sockets have TCP_NODELAY on, so a small write is sent at once and does not wait for the client
 * to acknowledge the write before it.
 *
 * @author Brian Pontarelli
 */
public class TCPNoDelayTest extends BaseTest {
  @Test(dataProvider = "schemes")
  public void smallFlushedWritesAreNotDelayed(String scheme) throws Exception {
    // Use case: A response written as two small flushed pieces arrives without the pause that Nagle's algorithm adds
    // while the client holds back its acknowledgement of the first piece.
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      OutputStream out = res.getOutputStream();
      out.write('a');
      res.flush();
      out.write('b');
      res.flush();
    };

    try (HTTPServer ignore = makeServer(scheme, handler).start();
         Socket socket = makeClientSocket(scheme)) {
      socket.setSoTimeout(10_000);
      InputStream in = socket.getInputStream();
      OutputStream out = socket.getOutputStream();
      byte[] request = """
          GET / HTTP/1.1\r
          Host: localhost\r
          \r
          """.getBytes(StandardCharsets.US_ASCII);

      // Send the requests one after another on the same connection and time each response.
      long[] millis = new long[21];
      for (int i = 0; i < millis.length; i++) {
        long start = System.nanoTime();
        out.write(request);
        out.flush();

        // The chunked body ends with a blank line, as the head does, so the same reader consumes both.
        String head = readResponseHead(in);
        String body = readResponseHead(in);
        millis[i] = (System.nanoTime() - start) / 1_000_000;

        assertTrue(head.startsWith("HTTP/1.1 200 "), "Unexpected response head [" + head + "]");
        assertEquals(body, "1\r\na\r\n1\r\nb\r\n0\r\n\r\n");
      }

      // The median ignores a stray slow response. Without TCP_NODELAY most responses wait tens of milliseconds.
      Arrays.sort(millis);
      long median = millis[millis.length / 2];
      assertTrue(median < 10, "The median response took [" + median + "] ms, so small writes are being delayed. " + Arrays.toString(millis));
    }
  }
}
