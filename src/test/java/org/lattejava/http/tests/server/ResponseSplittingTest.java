/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.Cookie;
import org.lattejava.http.server.internal.h2.*;

import static org.testng.Assert.*;

/**
 * Verifies that {@link HTTPTools#validateResponse} rejects CR, LF, and NUL in every attacker-influenceable response
 * surface, which would otherwise allow HTTP response splitting (see docs/design/2026-04-20-audit.md Vuln 4). The
 * choke point is shared by both protocols: {@link HTTPTools#writeResponsePreamble} calls it before writing the
 * HTTP/1.1 preamble, and {@code HTTP2OutputProtocol.commitHeaders} calls it before HPACK-encoding the response
 * HEADERS frame (RFC 9113 §8.2.1 forbids these octets in field values). Validation is concentrated at the
 * emission choke point rather than the setters so that direct mutation of the internal header map (via
 * {@code getHeadersMap()}) or a Cookie's public fields cannot bypass it.
 *
 * @author Brian Pontarelli
 */
public class ResponseSplittingTest extends BaseHTTP2RawTest {
  @DataProvider(name = "badHeaderNames")
  public static Object[][] badHeaderNames() {
    return new Object[][]{
        {"X-Evil\r\nInjected"},
        {"X-Evil: value\r\n"},
        {"has space"},
        {"has:colon"},
        {"has\ttab"},
        {"non-ascii-\u00e9"},
    };
  }

  @DataProvider(name = "splitValues")
  public static Object[][] splitValues() {
    return new Object[][]{
        {"foo\r\nSet-Cookie: evil=1"},
        {"foo\rbar"},
        {"foo\nbar"},
        {"foo\0bar"},
        {"\r"},
        {"\n"},
        {"\0"},
    };
  }

  @Test
  public void h2RejectsBadCookieValue() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.addCookie(new Cookie("session", "abc\r\nset-cookie: admin=true"));
      res.setStatus(200);
    };

    assertH2ServerErrorWithoutHandlerFields(handler);
  }

  @Test
  public void h2RejectsBadHeaderValue() throws Exception {
    HTTPHandler handler = (_, res) -> {
      res.setHeader("X-Bad", "value\r\nInjected: yes");
      res.setStatus(200);
    };

    assertH2ServerErrorWithoutHandlerFields(handler);
  }

  @Test
  public void preambleAcceptsBenignResponse() throws Exception {
    var response = new HTTPResponse();
    response.setStatus(200);
    response.setStatusMessage("OK");
    response.setHeader("Content-Type", "text/plain");
    response.addHeader("X-Custom", "some value");
    response.addCookie(new Cookie("session", "abc123"));

    var out = new ByteArrayOutputStream();
    HTTPTools.writeResponsePreamble(response, out);

    String preamble = out.toString();
    assertTrue(preamble.startsWith("HTTP/1.1 200 OK\r\n"), "Unexpected preamble start: " + preamble);
    assertTrue(preamble.contains("content-type: text/plain\r\n"));
    assertTrue(preamble.contains("x-custom: some value\r\n"));
    assertTrue(preamble.contains("Set-Cookie: session=abc123\r\n"));
    assertTrue(preamble.endsWith("\r\n\r\n"));
  }

  @Test
  public void preambleIncludesContextInErrorMessage() throws Exception {
    var response = new HTTPResponse();
    response.setHeader("Location", "/home\r\nSet-Cookie: evil=1");
    try {
      HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
      fail("Expected IllegalArgumentException.");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("response header [location]"), "Missing header context in message: " + expected.getMessage());
      assertTrue(expected.getMessage().contains("[0x0D]"), "Missing offending char in message: " + expected.getMessage());
    }
  }

  @Test(dataProvider = "splitValues", expectedExceptions = IllegalArgumentException.class)
  public void preambleRejectsAddedHeader(String value) throws Exception {
    var response = new HTTPResponse();
    response.addHeader("X-Custom", value);
    HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
  }

  @Test(dataProvider = "badHeaderNames", expectedExceptions = IllegalArgumentException.class)
  public void preambleRejectsBadHeaderName(String name) throws Exception {
    var response = new HTTPResponse();
    response.setHeader(name, "safe");
    HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
  }

  @Test
  public void preambleRejectsBadStatusMessage() throws Exception {
    var response = new HTTPResponse();
    response.setStatusMessage("Internal\r\n\r\n<html>");
    try {
      HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
      fail("Expected IllegalArgumentException for CRLF in status message.");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("status message"), "Missing 'status message' in: " + expected.getMessage());
    }
  }

  @Test
  public void preambleRejectsCookieWithBadDomain() throws Exception {
    var response = new HTTPResponse();
    var cookie = new Cookie("session", "abc");
    cookie.domain = "evil.com\r\nSet-Cookie: admin=true";
    response.addCookie(cookie);
    try {
      HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
      fail("Expected IllegalArgumentException for CRLF in cookie domain.");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("domain of cookie [session]"));
    }
  }

  @Test
  public void preambleRejectsCookieWithBadName() throws Exception {
    var response = new HTTPResponse();
    response.addCookie(new Cookie("bad name", "abc"));
    try {
      HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
      fail("Expected IllegalArgumentException for space in cookie name.");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("response header name"));
    }
  }

  @Test
  public void preambleRejectsCookieWithBadPath() throws Exception {
    var response = new HTTPResponse();
    var cookie = new Cookie("session", "abc");
    cookie.path = "/;Secure";
    response.addCookie(cookie);
    try {
      HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
      fail("Expected IllegalArgumentException for semicolon in cookie path.");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("path of cookie [session]"));
    }
  }

  @Test
  public void preambleRejectsCookieWithBadValue() throws Exception {
    var response = new HTTPResponse();
    response.addCookie(new Cookie("session", "abc\r\nSet-Cookie: admin=true"));
    try {
      HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
      fail("Expected IllegalArgumentException for CRLF in cookie value.");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("value of cookie [session]"));
    }
  }

  @Test
  public void preambleRejectsDirectMapMutation() throws Exception {
    var response = new HTTPResponse();
    response.setStatus(200);
    response.getHeadersMap().put("x-custom\r\n", new java.util.ArrayList<>(java.util.List.of("ok")));
    try {
      HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
      fail("Expected IllegalArgumentException for direct-map mutation with bad header name.");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("response header name"));
    }
  }

  @Test
  public void preambleRejectsEmptyHeaderName() throws Exception {
    var response = new HTTPResponse();
    response.getHeadersMap().put("", new java.util.ArrayList<>(java.util.List.of("safe")));
    try {
      HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
      fail("Expected IllegalArgumentException for empty header name.");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("must not be empty"));
    }
  }

  @Test(dataProvider = "splitValues", expectedExceptions = IllegalArgumentException.class)
  public void preambleRejectsRedirect(String uri) throws Exception {
    var response = new HTTPResponse();
    response.sendRedirect("/home" + uri, 302);
    HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
  }

  @Test(dataProvider = "splitValues", expectedExceptions = IllegalArgumentException.class)
  public void preambleRejectsSetHeader(String value) throws Exception {
    var response = new HTTPResponse();
    response.setHeader("Location", value);
    HTTPTools.writeResponsePreamble(response, new ByteArrayOutputStream());
  }

  @Test
  public void preambleWritesNoBytesOnFailure() throws Exception {
    var response = new HTTPResponse();
    response.setStatus(200);
    response.setHeader("X-Bad", "value\r\nInjected: yes");

    var out = new ByteArrayOutputStream();
    try {
      HTTPTools.writeResponsePreamble(response, out);
      fail("Expected IllegalArgumentException.");
    } catch (IllegalArgumentException expected) {
      // Validation runs up-front, so no bytes should have been written.
      assertEquals(out.size(), 0, "Preamble should not emit any bytes when validation fails. Got: " + out);
    }
  }

  @Test
  public void settersAcceptBadValuesSilently() {
    // The setters intentionally do not validate — validation happens at writeResponsePreamble. This test documents that contract so a
    // future change that re-adds setter-level validation would fail it and prompt deliberate re-alignment with the single-choke-point
    // design.
    var response = new HTTPResponse();
    response.setHeader("X-Bad", "value\r\nInjected: yes");
    response.setStatusMessage("Status\r\nwith CRLF");
    response.addCookie(new Cookie("ok", "value\r\nInjected"));
    response.sendRedirect("/home\r\nLocation: evil", 302);

    assertEquals(response.getHeader("X-Bad"), "value\r\nInjected: yes");
    assertEquals(response.getStatusMessage(), "Status\r\nwith CRLF");
  }

  @Test
  public void validateResponseAcceptsBenignResponse() {
    var response = new HTTPResponse();
    response.setStatus(200);
    response.setStatusMessage("OK");
    response.setHeader("Content-Type", "text/plain");
    response.addCookie(new Cookie("session", "abc123"));

    // Must not throw.
    HTTPTools.validateResponse(response);
  }

  @Test
  public void validateResponseRejectsBadCookieValue() {
    var response = new HTTPResponse();
    response.addCookie(new Cookie("session", "abc\r\nset-cookie: admin=true"));
    try {
      HTTPTools.validateResponse(response);
      fail("Expected IllegalArgumentException for CRLF in cookie value.");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("value of cookie [session]"));
    }
  }

  @Test
  public void validatorBenignInputsDoNotThrow() {
    HTTPTools.validateResponseFieldValue("Normal value with spaces and tabs\tand visible chars!~", "response header value");
    HTTPTools.validateResponseFieldValue(null, "response header value");
    HTTPTools.validateResponseFieldValue("", "response header value");

    HTTPTools.validateResponseHeaderName("X-Custom-Header");
    HTTPTools.validateResponseHeaderName("content-type");
    HTTPTools.validateResponseHeaderName(null);

    HTTPTools.validateResponseCookieAttribute("some-value_with.dashes", "cookie value");
    HTTPTools.validateResponseCookieAttribute(null, "cookie value");
    HTTPTools.validateResponseCookieAttribute("", "cookie value");
  }

  @Test
  public void validatorCookieAttributeRejectsSemicolon() {
    try {
      HTTPTools.validateResponseCookieAttribute("attacker; Secure", "cookie value");
      fail("Expected IllegalArgumentException for semicolon in cookie attribute.");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("cookie value"));
    }
  }

  /**
   * Runs one h2c request against the handler and asserts that the server answers with a server error that carries
   * nothing the handler set — i.e. validation fired before anything was HPACK-encoded and nothing splittable reached
   * the wire.
   */
  private void assertH2ServerErrorWithoutHandlerFields(HTTPHandler handler) throws Exception {
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    try (HTTPServer server = makeServer("http", handler, listener).withSendDateHeader(false).start();
         Socket sock = openH2CConnection(server.getActualPort())) {
      var out = sock.getOutputStream();
      writeFrameHeader(out, MINIMAL_HPACK_GET.length, 0x1, 0x4 | 0x1, 1); // HEADERS, END_HEADERS | END_STREAM
      out.write(MINIMAL_HPACK_GET);
      out.flush();

      // The first response HEADERS frame is the whole header block.
      sock.setSoTimeout(5000);
      byte[] block = awaitFrame(sock.getInputStream(), 0x1, 0x4);
      var fields = new HPACKDecoder(new HPACKDynamicTable(4096)).decode(block);
      assertEquals(fields, List.of(new HPACKDynamicTable.HeaderField(":status", "500")));
    }
  }
}
