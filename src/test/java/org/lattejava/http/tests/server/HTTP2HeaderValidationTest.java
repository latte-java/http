/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.server.internal.h2.HPACKDynamicTable;
import org.lattejava.http.server.internal.h2.HPACKEncoder;
import org.lattejava.http.server.internal.h2.HTTP2Tools;

import static org.testng.Assert.*;

/**
 * Unit tests for HPACK pseudo-header / connection-specific-header validation per RFC 9113 §8.1.2.* and the field
 * name/value character rules of §8.2.1. Each test sends a hand-crafted HEADERS frame over a raw h2c prior-knowledge
 * socket and asserts that the server responds with RST_STREAM(PROTOCOL_ERROR) for violations, or with a 200 response
 * for the positive sanity cases.
 *
 * @author Daniel DeGroff
 */
public class HTTP2HeaderValidationTest extends BaseHTTP2RawTest {
  // ─── helpers ────────────────────────────────────────────────────────────────────────────────────

  /**
   * Builds a valid HPACK block for a GET / request with the supplied extra headers appended.
   */
  private byte[] hpackWith(List<HPACKDynamicTable.HeaderField> extraHeaders) {
    var table = new HPACKDynamicTable(4096);
    var encoder = new HPACKEncoder(table);
    var fields = new ArrayList<HPACKDynamicTable.HeaderField>();
    fields.add(new HPACKDynamicTable.HeaderField(":method", "GET"));
    fields.add(new HPACKDynamicTable.HeaderField(":path", "/"));
    fields.add(new HPACKDynamicTable.HeaderField(":scheme", "http"));
    fields.add(new HPACKDynamicTable.HeaderField(":authority", "localhost"));
    fields.addAll(extraHeaders);
    return encoder.encode(fields);
  }

  /**
   * Drains inbound frames until a response HEADERS frame arrives and returns {streamId, first byte of its header
   * block}. Fails on a GOAWAY or EOF first.
   */
  private int[] awaitResponseHeaders(InputStream in) throws Exception {
    while (true) {
      int[] header = readFrameHeader(in);
      byte[] payload = in.readNBytes(header[3]);
      assertEquals(payload.length, header[3], "EOF while reading a frame payload");
      if (header[0] == 0x1) {
        return new int[]{header[2], payload[0] & 0xFF};
      }
      if (header[0] == 0x7) {
        fail("Expected a response but got GOAWAY with error code [" + goawayErrorCode(payload) + "]");
      }
    }
  }

  /**
   * Builds a HPACK block from exactly the supplied fields (no default request pseudo-headers added).
   */
  private byte[] hpackExact(List<HPACKDynamicTable.HeaderField> fields) {
    var table = new HPACKDynamicTable(4096);
    var encoder = new HPACKEncoder(table);
    return encoder.encode(fields);
  }

  /**
   * Builds a HPACK block for a GET / request whose only authority information is the supplied {@code :authority} and
   * {@code host} fields, given as name and value pairs. A {@code :authority} field goes first, with the pseudo-headers.
   */
  private byte[] hpackWithHosts(String... hostFields) {
    var fields = new ArrayList<HPACKDynamicTable.HeaderField>();
    fields.add(new HPACKDynamicTable.HeaderField(":method", "GET"));
    fields.add(new HPACKDynamicTable.HeaderField(":path", "/"));
    fields.add(new HPACKDynamicTable.HeaderField(":scheme", "http"));
    for (int i = 0; i < hostFields.length; i += 2) {
      fields.add(new HPACKDynamicTable.HeaderField(hostFields[i], hostFields[i + 1]));
    }
    return hpackExact(fields);
  }

  /**
   * Sends a GET / request with the supplied host fields and asserts that its stream is reset with PROTOCOL_ERROR
   * before the handler runs, and that the next request on the same connection is answered.
   */
  private void assertStreamResetAndConnectionServes(String[] hostFields) throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var handlerCalls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handlerCalls.incrementAndGet();
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, listener).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // The stream with the malformed host fields is reset.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1, hpackWithHosts(hostFields));
      out.flush();
      assertEquals(readUntilRstStream(in), 0x1);
      assertEquals(handlerCalls.get(), 0);

      // A following request on the same connection is answered.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 3, hpackWith(List.of()));
      out.flush();
      assertEquals(readUntilResponseHeaders(in), 3);
      assertEquals(handlerCalls.get(), 1);
    }
  }

  // ─── §8.1.2/1: uppercase header name ────────────────────────────────────────────────────────────

  /**
   * RFC 9113 §8.1.2/1 — header names MUST be lowercase. An uppercase header name must trigger
   * RST_STREAM(PROTOCOL_ERROR).
   */
  @Test
  public void uppercase_header_name_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        // Encode a HEADERS block that includes an uppercase header name (violates RFC 9113 §8.1.2/1).
        byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("Content-Type", "text/plain")));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1 /* END_HEADERS|END_STREAM */, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for uppercase header; got: " + errorCode);
      }
    }
  }

  @Test
  public void content_type_with_unknown_charset_is_bad_request_on_that_stream() throws Exception {
    // Use case: A Content-Type whose charset can't be decoded is answered with a 400 on its own stream without calling
    // the handler, and the connection keeps serving new streams.
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var handlerCalls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handlerCalls.incrementAndGet();
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, listener).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // The stream with the bad Content-Type gets a 400 response.
      byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("content-type", "text/plain; charset=bogus")));
      writeFrameHeader(out, block.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1);
      out.write(block);
      out.flush();
      byte[] responseBlock = awaitFrame(in, 0x1 /* HEADERS */, 0x4 /* END_HEADERS */);
      assertEquals(responseBlock[0], (byte) 0x8C, "Expected the indexed [:status: 400] field first");
      assertEquals(handlerCalls.get(), 0);

      // A following request on the same connection is answered.
      block = hpackWith(List.of());
      writeFrameHeader(out, block.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 3);
      out.write(block);
      out.flush();
      assertEquals(readUntilResponseHeaders(in), 3);
      assertEquals(handlerCalls.get(), 1);
    }
  }

  @DataProvider
  public Object[][] contentTypesWithOddParameters() {
    return new Object[][]{
        // An empty parameter, which RFC 9110 section 5.6.6 allows.
        {"text/plain;;charset=UTF-8"},
        // An extended parameter that ends before its value.
        {"text/plain; a*'"},
        // A quote that is never closed.
        {"text/plain; a=\""},
    };
  }

  @Test(dataProvider = "contentTypesWithOddParameters")
  public void content_type_with_odd_parameter_is_served(String contentType) throws Exception {
    // Use case: A Content-Type with an empty or malformed parameter gets the handler's response on its stream.
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("content-type", contentType)));
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1, block);
      out.flush();
      byte[] responseBlock = awaitFrame(sock.getInputStream(), 0x1 /* HEADERS */, 0x4 /* END_HEADERS */);
      assertEquals(responseBlock[0], (byte) 0x88, "Expected the indexed [:status: 200] field first");
    }
  }

  @Test
  public void content_type_that_cannot_be_decoded_leaves_a_concurrent_stream_alone() throws Exception {
    // Use case: While one request is being handled, a second stream whose Content-Type can't be decoded gets a 400 of
    // its own. The connection stays open and the first request is still answered.
    var firstStarted = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    var handlerCalls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handlerCalls.incrementAndGet();
      firstStarted.countDown();
      release.await();
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, sniffListener()).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // The first request reaches the handler and waits there.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1, hpackWith(List.of()));
      out.flush();
      assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

      // The second stream is answered with a 400 and no handler call.
      byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("content-type", "text/plain; charset=%zz")));
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 3, block);
      out.flush();
      int[] header = awaitResponseHeaders(in);
      assertEquals(header[0], 3);
      assertEquals(header[1], 0x8C, "Expected the indexed [:status: 400] field first");
      assertEquals(handlerCalls.get(), 1);

      // The first request is answered once its handler returns.
      release.countDown();
      header = awaitResponseHeaders(in);
      assertEquals(header[0], 1);
      assertEquals(header[1], 0x88, "Expected the indexed [:status: 200] field first");
    }
  }

  @Test
  public void header_failure_of_any_kind_is_returned_to_the_caller() {
    // Use case: A failure other than a bad request while a header is applied is returned like one, not thrown, so that
    // the thread reading the connection's frames survives it.
    var failure = new IllegalStateException("Not a bad request");
    var request = new HTTPRequest() {
      @Override
      public void addHeader(String name, String value) {
        throw failure;
      }
    };

    assertSame(HTTP2Tools.populateRequest(request, List.of(new HPACKDynamicTable.HeaderField("accept", "text/plain"))), failure);
  }

  @Test
  public void multipart_without_boundary_is_served_when_the_body_is_not_parsed() throws Exception {
    // Use case: A multipart Content-Type with no boundary is not rejected when the handler never parses the body as
    // form data, so the request gets the handler's response.
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("content-type", "multipart/form-data")));
      writeFrameHeader(out, block.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1);
      out.write(block);
      out.flush();
      byte[] responseBlock = awaitFrame(sock.getInputStream(), 0x1 /* HEADERS */, 0x4 /* END_HEADERS */);
      assertEquals(responseBlock[0], (byte) 0x88, "Expected the indexed [:status: 200] field first");
    }
  }

  // ─── §8.1.2.1: pseudo-header rules ──────────────────────────────────────────────────────────────

  /**
   * RFC 9113 §8.1.2.1 — unknown pseudo-headers (e.g. {@code :foo}) MUST trigger RST_STREAM(PROTOCOL_ERROR).
   */
  @Test
  public void unknown_pseudo_header_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackExact(List.of(
            new HPACKDynamicTable.HeaderField(":method", "GET"),
            new HPACKDynamicTable.HeaderField(":path", "/"),
            new HPACKDynamicTable.HeaderField(":scheme", "http"),
            new HPACKDynamicTable.HeaderField(":authority", "localhost"),
            new HPACKDynamicTable.HeaderField(":foo", "bar")  // unknown pseudo-header
        ));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for unknown pseudo-header :foo; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.1.2.1 — response pseudo-header {@code :status} in a client request MUST trigger
   * RST_STREAM(PROTOCOL_ERROR).
   */
  @Test
  public void response_pseudo_header_in_request_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackExact(List.of(
            new HPACKDynamicTable.HeaderField(":method", "GET"),
            new HPACKDynamicTable.HeaderField(":path", "/"),
            new HPACKDynamicTable.HeaderField(":scheme", "http"),
            new HPACKDynamicTable.HeaderField(":authority", "localhost"),
            new HPACKDynamicTable.HeaderField(":status", "200")  // response-only pseudo-header
        ));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for :status in request; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.1.2.1 — a pseudo-header appearing after a regular header MUST trigger RST_STREAM(PROTOCOL_ERROR).
   */
  @Test
  public void pseudo_header_after_regular_header_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackExact(List.of(
            new HPACKDynamicTable.HeaderField(":method", "GET"),
            new HPACKDynamicTable.HeaderField(":path", "/"),
            new HPACKDynamicTable.HeaderField(":scheme", "http"),
            new HPACKDynamicTable.HeaderField("x-custom", "value"),    // regular header first
            new HPACKDynamicTable.HeaderField(":authority", "localhost")  // pseudo after regular
        ));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for pseudo after regular; got: " + errorCode);
      }
    }
  }

  // ─── §8.1.2.2: connection-specific headers ──────────────────────────────────────────────────────

  /**
   * RFC 9113 §8.1.2.2 — {@code Connection} is a connection-specific header forbidden in HTTP/2. Must trigger
   * RST_STREAM(PROTOCOL_ERROR).
   */
  @Test
  public void connection_header_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("connection", "close")));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for Connection header; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.1.2.2 — {@code TE} with any value other than {@code trailers} is forbidden. Must trigger
   * RST_STREAM(PROTOCOL_ERROR).
   */
  @Test
  public void te_gzip_header_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("te", "gzip")));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for TE: gzip; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.1.2.2 — {@code TE: trailers} is the only allowed TE value in HTTP/2. A valid request with
   * {@code TE: trailers} MUST be accepted and return a 200 response.
   */
  @Test
  public void te_trailers_is_allowed() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("te", "trailers")));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int streamId = readUntilResponseHeaders(sock.getInputStream());
        assertEquals(streamId, 1, "Expected 200 response headers on stream 1 for TE: trailers; got stream: " + streamId);
      }
    }
  }

  // ─── §8.1.2.3: missing required pseudo-headers ──────────────────────────────────────────────────

  /**
   * RFC 9113 §8.1.2.3 — missing {@code :method} MUST trigger RST_STREAM(PROTOCOL_ERROR).
   */
  @Test
  public void missing_method_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackExact(List.of(
            // :method intentionally absent
            new HPACKDynamicTable.HeaderField(":path", "/"),
            new HPACKDynamicTable.HeaderField(":scheme", "http"),
            new HPACKDynamicTable.HeaderField(":authority", "localhost")
        ));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for missing :method; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.1.2.3 — empty {@code :path} MUST trigger RST_STREAM(PROTOCOL_ERROR).
   */
  @Test
  public void empty_path_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackExact(List.of(
            new HPACKDynamicTable.HeaderField(":method", "GET"),
            new HPACKDynamicTable.HeaderField(":path", ""),  // empty :path — violation
            new HPACKDynamicTable.HeaderField(":scheme", "http"),
            new HPACKDynamicTable.HeaderField(":authority", "localhost")
        ));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for empty :path; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.1.2.3 — duplicated {@code :method} MUST trigger RST_STREAM(PROTOCOL_ERROR).
   */
  @Test
  public void duplicated_method_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackExact(List.of(
            new HPACKDynamicTable.HeaderField(":method", "GET"),
            new HPACKDynamicTable.HeaderField(":method", "POST"),  // duplicate
            new HPACKDynamicTable.HeaderField(":path", "/"),
            new HPACKDynamicTable.HeaderField(":scheme", "http"),
            new HPACKDynamicTable.HeaderField(":authority", "localhost")
        ));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for duplicated :method; got: " + errorCode);
      }
    }
  }

  // ─── §8.3.1: host and :authority ────────────────────────────────────────────────────────────────

  @Test(dataProvider = "conflictingHosts")
  public void host_that_conflicts_with_authority_or_repeats_triggers_rst_stream(String[] hostFields) throws Exception {
    // Use case: A request whose host field differs from :authority, or that has more than one host field, is
    // malformed: the stream is reset with PROTOCOL_ERROR, the handler never runs and the connection keeps serving.
    // Spec: RFC 9113 §8.3.1.
    assertStreamResetAndConnectionServes(hostFields);
  }

  @DataProvider
  public Object[][] conflictingHosts() {
    return new Object[][]{
        // A host that names another server than :authority
        {new String[]{":authority", "a.example", "host", "b.example"}},
        // The same name with another port
        {new String[]{":authority", "a.example", "host", "a.example:8080"}},
        // The same name in another case: the comparison is exact
        {new String[]{":authority", "a.example", "host", "A.example"}},
        // Two host fields that differ, without :authority
        {new String[]{"host", "a.example", "host", "b.example"}},
        // Two host fields that are the same, without :authority
        {new String[]{"host", "a.example", "host", "a.example"}},
        // Two host fields that both match :authority
        {new String[]{":authority", "a.example", "host", "a.example", "host", "a.example"}}
    };
  }

  @Test(dataProvider = "missingHosts")
  public void request_without_a_host_triggers_rst_stream(String[] hostFields) throws Exception {
    // Use case: A request that names no host, because it has neither :authority nor a host field or only empty ones,
    // is malformed: the stream is reset with PROTOCOL_ERROR, the handler never runs and the connection keeps serving.
    // Spec: RFC 9110 §4.2.1 and §4.2.2, RFC 9113 §8.3.1.
    assertStreamResetAndConnectionServes(hostFields);
  }

  @DataProvider
  public Object[][] missingHosts() {
    return new Object[][]{
        // Neither :authority nor a host field
        {new String[]{}},
        // An empty :authority
        {new String[]{":authority", ""}},
        // An empty host field
        {new String[]{"host", ""}},
        // An empty :authority and an empty host field
        {new String[]{":authority", "", "host", ""}}
    };
  }

  @Test(dataProvider = "consistentHosts")
  public void host_that_matches_authority_or_stands_alone_reaches_the_handler(String[] hostFields) throws Exception {
    // Use case: A request with only :authority, only a host field, or both with the same value is served, and the
    // handler reads that one value from the request's host and from its Host header.
    // Spec: RFC 9113 §8.3.1.
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var host = new AtomicReference<String>();
    var hostHeaders = new AtomicReference<List<String>>();
    HTTPHandler handler = (req, res) -> {
      host.set(req.getHost());
      hostHeaders.set(req.getHeaders("Host"));
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, listener).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1, hpackWithHosts(hostFields));
      out.flush();
      byte[] responseBlock = awaitFrame(sock.getInputStream(), 0x1 /* HEADERS */, 0x4 /* END_HEADERS */);
      assertEquals(responseBlock[0], (byte) 0x88, "Expected the indexed [:status: 200] field first");

      // Every value the handler can read for the host is the one the client sent.
      assertEquals(host.get(), "a.example");
      assertEquals(Set.copyOf(hostHeaders.get()), Set.of("a.example:8080"));
    }
  }

  @DataProvider
  public Object[][] consistentHosts() {
    return new Object[][]{
        {new String[]{":authority", "a.example:8080"}},
        {new String[]{"host", "a.example:8080"}},
        {new String[]{":authority", "a.example:8080", "host", "a.example:8080"}}
    };
  }

  // ─── §8.2.1: field name and value character rules ───────────────────────────────────────────────

  /**
   * RFC 9113 §8.2.1 — a field value MUST NOT start with SP or HTAB. HPACK values are length-prefixed, so there is no
   * OWS to strip; edge whitespace is malformed and must trigger RST_STREAM(PROTOCOL_ERROR), not be trimmed.
   */
  @Test
  public void value_with_leading_space_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("x-padded", " value")));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for leading-space value; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.2.1 — a field value MUST NOT end with SP or HTAB.
   */
  @Test
  public void value_with_trailing_tab_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("x-padded", "value\t")));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for trailing-tab value; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.2.1 — a field value MUST NOT contain CR or LF at any position. This is the header-injection primitive
   * for anything downstream that logs fields or re-serializes them to HTTP/1.1.
   */
  @Test
  public void value_with_embedded_crlf_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("x-evil", "a\r\nx-injected: 1")));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for embedded CRLF in value; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.2.1 — a field value MUST NOT contain NUL at any position.
   */
  @Test
  public void value_with_embedded_nul_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("x-evil", "a\u0000b")));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for embedded NUL in value; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.2.1 sanity check — whitespace strictly inside a value is legal and the request MUST succeed. Guards
   * the edge-whitespace check against over-rejection.
   */
  @Test
  public void value_with_internal_whitespace_is_allowed() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (req, res) -> res.setStatus("a  b\tc".equals(req.getHeader("x-ok")) ? 200 : 500);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("x-ok", "a  b\tc")));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int streamId = readUntilResponseHeaders(sock.getInputStream());
        assertEquals(streamId, 1, "Expected 200 response on stream 1 for internal whitespace in value; got stream: " + streamId);
      }
    }
  }

  /**
   * RFC 9113 §8.2.1 — field names must be valid tokens (RFC 9110 §5.1). HPACK can encode arbitrary bytes in the name
   * string, so a non-token character (here an SP) must trigger RST_STREAM(PROTOCOL_ERROR).
   */
  @Test
  public void name_with_invalid_token_character_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("bad name", "x")));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for non-token name; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.2.1 — a zero-length field name is not a token and must trigger RST_STREAM(PROTOCOL_ERROR).
   */
  @Test
  public void empty_header_name_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (_, res) -> res.setStatus(200);
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();
        byte[] block = hpackWith(List.of(new HPACKDynamicTable.HeaderField("", "x")));
        writeFrameHeader(out, block.length, 0x1, 0x4 | 0x1, 1);
        out.write(block);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for empty header name; got: " + errorCode);
      }
    }
  }

  // ─── §8.3.1: :authority and host values ─────────────────────────────────────────────────────────

  @Test(dataProvider = "invalidAuthorities")
  public void authority_or_host_that_is_not_a_host_and_port_triggers_rst_stream(String why, String name, String value) throws Exception {
    // Use case: A request whose :authority or host field is not a host with an optional port is malformed: the stream
    // is reset with PROTOCOL_ERROR, the handler never runs and the connection keeps serving.
    // Spec: RFC 9113 §8.3.1.
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var handlerCalls = new AtomicInteger();
    HTTPHandler handler = (_, res) -> {
      handlerCalls.incrementAndGet();
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, listener).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();
      var in = sock.getInputStream();

      // The stream with the invalid value is reset.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1, hpackWithAuthority(name, value));
      out.flush();
      assertEquals(readUntilRstStream(in), 0x1, why);
      assertEquals(handlerCalls.get(), 0, why);

      // A following request on the same connection is answered.
      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 3, hpackWith(List.of()));
      out.flush();
      assertEquals(readUntilResponseHeaders(in), 3, why);
      assertEquals(handlerCalls.get(), 1, why);
    }
  }

  @DataProvider
  public Object[][] invalidAuthorities() {
    return new Object[][]{
        // What the value has that a host with an optional port can't have, the field, the value
        {"user information", ":authority", "admin@a.example"},
        {"user information with a password", ":authority", "admin:secret@a.example"},
        {"another host after a port and an at sign", ":authority", "a.example:443@b.example"},
        {"a path", ":authority", "a.example/path"},
        {"a comma followed by a space", ":authority", "a.example, b.example"},
        {"a port that is not a number", ":authority", "a.example:http"},
        {"an IPv6 address without square brackets", ":authority", "::1"},
        {"user information", "host", "admin@a.example"},
        {"a path", "host", "a.example/path"},
        {"a comma followed by a space", "host", "a.example, b.example"},
        {"a port above the highest port", "host", "a.example:65536"}
    };
  }

  @Test(dataProvider = "validAuthorities")
  public void authority_or_host_that_is_a_host_and_port_reaches_the_handler(String why, String name, String value, String expectedHost,
                                                                             int expectedPort, String expectedBaseURL)
      throws Exception {
    // Use case: A request whose :authority or host field is a registered name, an IPv4 address or an IPv6 address in
    // square brackets, with or without a port, is served, and the handler reads the host, the port and the base URL
    // the client sent.
    // Spec: RFC 9113 §8.3.1, RFC 3986 §3.2.2.
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var actual = new AtomicReference<String>();
    HTTPHandler handler = (req, res) -> {
      actual.set(req.getHost() + " " + req.getPort() + " " + req.getBaseURL());
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, listener).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1, hpackWithAuthority(name, value));
      out.flush();
      byte[] responseBlock = awaitFrame(sock.getInputStream(), 0x1 /* HEADERS */, 0x4 /* END_HEADERS */);
      assertEquals(responseBlock[0], (byte) 0x88, "Expected the indexed [:status: 200] field first for " + why);
      assertEquals(actual.get(), expectedHost + " " + expectedPort + " " + expectedBaseURL, why);
    }
  }

  @DataProvider
  public Object[][] validAuthorities() {
    return new Object[][]{
        // What the value is, the field, the value, then the host, port and base URL the handler reads
        {"a name with a port", ":authority", "A.example:8080", "A.example", 8080, "http://a.example:8080"},
        {"a name with a trailing dot and an underscore", ":authority", "sky_net.example.", "sky_net.example.", 80, "http://sky_net.example."},
        {"an IPv4 address with a port", ":authority", "127.0.0.1:4242", "127.0.0.1", 4242, "http://127.0.0.1:4242"},
        {"an IPv6 address", ":authority", "[2001:db8::1]", "[2001:db8::1]", 80, "http://[2001:db8::1]"},
        {"an IPv6 address with a port", ":authority", "[::1]:4242", "[::1]", 4242, "http://[::1]:4242"},
        {"an IPv6 address with a port", "host", "[::1]:4242", "[::1]", 4242, "http://[::1]:4242"}
    };
  }

  @Test(dataProvider = "forwardedHosts")
  public void forwarded_host(String why, String forwardedHost, String expectedHost, String expectedBaseURL, boolean ignored)
      throws Exception {
    // Use case: An x-forwarded-host that is a host with an optional port replaces the host and base URL of the
    // request, also for an IPv6 address in square brackets. One that isn't is ignored: the handler reads the host of
    // :authority, and the server logs once, at debug level, that it ignored the header.
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var actual = new AtomicReference<String>();
    var logged = new CopyOnWriteArrayList<String>();
    HTTPHandler handler = (req, res) -> {
      actual.set(req.getHost() + " " + req.getBaseURL());
      res.setStatus(200);
    };
    try (var ignore = captureServerLog("Ignoring the X-Forwarded-Host header", logged);
         var server = makeServer("http", handler, listener).start();
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(5000);
      var out = sock.getOutputStream();

      writeFrame(out, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1, requestBlock("GET", "x-forwarded-host", forwardedHost));
      out.flush();
      byte[] responseBlock = awaitFrame(sock.getInputStream(), 0x1 /* HEADERS */, 0x4 /* END_HEADERS */);
      assertEquals(responseBlock[0], (byte) 0x88, "Expected the indexed [:status: 200] field first for " + why);
    }

    assertEquals(actual.get(), expectedHost + " " + expectedBaseURL, why);
    assertEquals(logged, ignored ? List.of("FINE " + forwardedHost) : List.of(), why);
  }

  @DataProvider
  public Object[][] forwardedHosts() {
    return new Object[][]{
        // What the forwarded value is, the X-Forwarded-Host value, the host and base URL the handler reads, whether
        // the header is ignored
        {"user information and a path", "localhost@skynet.example/x", "localhost", "http://localhost", true},
        {"a port that is not a number", "skynet.example:http", "localhost", "http://localhost", true},
        {"an IPv6 address without square brackets", "::1", "localhost", "http://localhost", true},
        {"a name with a port", "skynet.example:8443", "skynet.example", "http://skynet.example:8443", false},
        {"an IPv6 address", "[2001:db8::1]", "[2001:db8::1]", "http://[2001:db8::1]", false},
        {"an IPv6 address with a port", "[::1]:8443", "[::1]", "http://[::1]:8443", false}
    };
  }

  /**
   * Builds a HPACK block for a GET / request whose only authority information is the supplied field.
   */
  private byte[] hpackWithAuthority(String name, String value) {
    var fields = new ArrayList<HPACKDynamicTable.HeaderField>();
    fields.add(new HPACKDynamicTable.HeaderField(":method", "GET"));
    fields.add(new HPACKDynamicTable.HeaderField(":path", "/"));
    fields.add(new HPACKDynamicTable.HeaderField(":scheme", "http"));
    fields.add(new HPACKDynamicTable.HeaderField(name, value));
    return hpackExact(fields);
  }

  // ─── §8.1.2.6: content-length mismatch ──────────────────────────────────────────────────────────

  /**
   * RFC 9113 §8.1.2.6 — content-length declared as 5 but DATA payload is 3 bytes: under-delivery.
   * RST_STREAM(PROTOCOL_ERROR) must be sent when END_STREAM arrives.
   */
  @Test
  public void content_length_under_delivery_triggers_rst_stream() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (req, res) -> {
      try {
        req.getInputStream().readAllBytes();
      } catch (Exception ignore) {
      }
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();

        // HEADERS for a POST with content-length: 5, no END_STREAM.
        byte[] block = hpackExact(List.of(
            new HPACKDynamicTable.HeaderField(":method", "POST"),
            new HPACKDynamicTable.HeaderField(":path", "/"),
            new HPACKDynamicTable.HeaderField(":scheme", "http"),
            new HPACKDynamicTable.HeaderField(":authority", "localhost"),
            new HPACKDynamicTable.HeaderField("content-length", "5")
        ));
        writeFrameHeader(out, block.length, 0x1, 0x4 /* END_HEADERS only */, 1);
        out.write(block);

        // DATA: only 3 bytes, but END_STREAM — content-length mismatch.
        byte[] data = {1, 2, 3};
        writeFrameHeader(out, data.length, 0x0, 0x1 /* END_STREAM */, 1);
        out.write(data);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for content-length under-delivery; got: " + errorCode);
      }
    }
  }

  /**
   * RFC 9113 §8.1.2.6 — content-length declared as 3 but DATA payload is 5 bytes: over-delivery.
   * RST_STREAM(PROTOCOL_ERROR) must be sent immediately when the DATA frame exceeds the declared length.
   */
  @Test
  public void content_length_over_delivery_triggers_rst_stream() throws Exception {
    // Use case: A request body longer than its declared content-length is malformed, so the stream is reset with
    // PROTOCOL_ERROR.
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    // The handler reads the body so that it can't answer before the DATA frame arrives. An early response would end
    // with RST_STREAM(NO_ERROR) and the DATA frame would be ignored.
    HTTPHandler handler = (req, res) -> {
      try {
        req.getInputStream().readAllBytes();
      } catch (Exception ignore) {
      }
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();

        // HEADERS for a POST with content-length: 3, no END_STREAM.
        byte[] block = hpackExact(List.of(
            new HPACKDynamicTable.HeaderField(":method", "POST"),
            new HPACKDynamicTable.HeaderField(":path", "/"),
            new HPACKDynamicTable.HeaderField(":scheme", "http"),
            new HPACKDynamicTable.HeaderField(":authority", "localhost"),
            new HPACKDynamicTable.HeaderField("content-length", "3")
        ));
        writeFrameHeader(out, block.length, 0x1, 0x4 /* END_HEADERS only */, 1);
        out.write(block);

        // DATA: 5 bytes — exceeds declared content-length of 3.
        byte[] data = {1, 2, 3, 4, 5};
        writeFrameHeader(out, data.length, 0x0, 0x1 /* END_STREAM */, 1);
        out.write(data);
        out.flush();

        sock.setSoTimeout(5000);
        int errorCode = readUntilRstStream(sock.getInputStream());
        assertEquals(errorCode, 0x1, "Expected RST_STREAM(PROTOCOL_ERROR=0x1) for content-length over-delivery; got: " + errorCode);
      }
    }
  }

  @Test(dataProvider = "invalidContentLengths")
  public void content_length_that_is_not_digits_triggers_rst_stream(String contentLength) throws Exception {
    // Use case: A content-length that is empty or has a sign character isn't one or more digits, so the stream is
    // reset with PROTOCOL_ERROR and the handler never runs.
    // Spec: RFC 9110 §8.6 and RFC 9113 §8.1.1.
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    var handlerCalled = new AtomicBoolean(false);
    HTTPHandler handler = (_, res) -> {
      handlerCalled.set(true);
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();

        // HEADERS for a POST with the invalid content-length, followed by a DATA frame.
        byte[] block = hpackExact(List.of(
            new HPACKDynamicTable.HeaderField(":method", "POST"),
            new HPACKDynamicTable.HeaderField(":path", "/"),
            new HPACKDynamicTable.HeaderField(":scheme", "http"),
            new HPACKDynamicTable.HeaderField(":authority", "localhost"),
            new HPACKDynamicTable.HeaderField("content-length", contentLength)
        ));
        writeFrameHeader(out, block.length, 0x1, 0x4 /* END_HEADERS only */, 1);
        out.write(block);
        byte[] data = {1, 2, 3};
        writeFrameHeader(out, data.length, 0x0, 0x1 /* END_STREAM */, 1);
        out.write(data);
        out.flush();

        sock.setSoTimeout(5000);
        assertEquals(readUntilRstStream(sock.getInputStream()), 0x1);
        assertFalse(handlerCalled.get());
      }
    }
  }

  @DataProvider
  public Object[][] invalidContentLengths() {
    return new Object[][]{
        {""},
        {"+3"}
    };
  }

  /**
   * RFC 9113 §8.1.2.6 sanity check — content-length declared as 5 with exactly 5-byte DATA payload MUST succeed and
   * return a 200 response.
   */
  @Test
  public void content_length_exact_match_succeeds() throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    HTTPHandler handler = (req, res) -> {
      try {
        req.getInputStream().readAllBytes();
      } catch (Exception ignore) {
      }
      res.setStatus(200);
    };
    try (var server = makeServer("http", handler, listener).start()) {
      try (var sock = openH2CConnection(server.getActualPort())) {
        var out = sock.getOutputStream();

        byte[] block = hpackExact(List.of(
            new HPACKDynamicTable.HeaderField(":method", "POST"),
            new HPACKDynamicTable.HeaderField(":path", "/"),
            new HPACKDynamicTable.HeaderField(":scheme", "http"),
            new HPACKDynamicTable.HeaderField(":authority", "localhost"),
            new HPACKDynamicTable.HeaderField("content-length", "5")
        ));
        writeFrameHeader(out, block.length, 0x1, 0x4 /* END_HEADERS only */, 1);
        out.write(block);

        // DATA: exactly 5 bytes with END_STREAM.
        byte[] data = {1, 2, 3, 4, 5};
        writeFrameHeader(out, data.length, 0x0, 0x1 /* END_STREAM */, 1);
        out.write(data);
        out.flush();

        sock.setSoTimeout(5000);
        int streamId = readUntilResponseHeaders(sock.getInputStream());
        assertEquals(streamId, 1, "Expected 200 response on stream 1 for exact content-length match; got stream: " + streamId);
      }
    }
  }
}
