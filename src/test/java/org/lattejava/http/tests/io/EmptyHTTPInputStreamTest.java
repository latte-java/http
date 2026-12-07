/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.io;

import module java.base;
import module java.net.http;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.tests.server.BaseTest;

import static org.testng.Assert.*;

public class EmptyHTTPInputStreamTest extends BaseTest {
  private final EmptyHTTPInputStream stream = EmptyHTTPInputStream.INSTANCE;

  @Test
  public void bodylessRequestUsesTheEmptyStream() throws Exception {
    // Use case: A request without a body gives the handler the shared empty stream, which reads as an empty body.
    var observed = new AtomicReference<InputStream>();
    var body = new AtomicReference<byte[]>();
    HTTPHandler handler = (req, res) -> {
      observed.set(req.getInputStream());
      body.set(req.getInputStream().readAllBytes());
      res.setStatus(200);
    };

    try (var client = makeClient("http", null); var ignore = makeServer("http", handler).start()) {
      var response = client.send(HttpRequest.newBuilder().uri(makeURI("http", "")).GET().build(),
          HttpResponse.BodyHandlers.discarding());
      assertEquals(response.statusCode(), 200);
    }

    assertSame(observed.get(), EmptyHTTPInputStream.INSTANCE);
    assertEquals(body.get().length, 0);
  }

  @Test
  public void bulkReads() {
    // Use case: Bulk read helpers return empty results, and a zero length read returns zero rather than end of stream.
    assertEquals(stream.read(new byte[0]), 0);
    assertEquals(stream.read(new byte[4]), -1);
    assertEquals(stream.read(new byte[4], 1, 0), 0);
    assertEquals(stream.read(new byte[4], 1, 2), -1);
    assertEquals(stream.readAllBytes().length, 0);
    assertEquals(stream.readNBytes(4).length, 0);
    assertEquals(stream.readNBytes(new byte[4], 0, 4), 0);
    assertEquals(stream.transferTo(new ByteArrayOutputStream()), 0L);
  }

  @Test
  public void closeAndDrainAreNoOps() {
    // Use case: Closing or draining the shared stream does nothing, so it stays usable for the next bodyless request.
    stream.close();
    assertEquals(stream.drain(), 0);
    assertEquals(stream.read(), -1);
    assertEquals(stream.available(), 0);
  }

  @Test
  public void invalidArguments() {
    // Use case: Out of range offsets and lengths and a negative length are rejected the same way other streams reject
    // them.
    expectThrows(IndexOutOfBoundsException.class, () -> stream.read(new byte[4], 3, 2));
    expectThrows(IndexOutOfBoundsException.class, () -> stream.readNBytes(new byte[4], -1, 1));
    var e = expectThrows(IllegalArgumentException.class, () -> stream.readNBytes(-1));
    assertEquals(e.getMessage(), "len < 0");
  }

  @Test
  public void singleByteReadAndSkip() throws IOException {
    // Use case: A single byte read reports end of stream, skipping skips nothing, and skipping a required byte fails.
    assertEquals(stream.read(), -1);
    assertEquals(stream.skip(10), 0L);
    stream.skipNBytes(0);
    expectThrows(EOFException.class, () -> stream.skipNBytes(1));
  }
}
