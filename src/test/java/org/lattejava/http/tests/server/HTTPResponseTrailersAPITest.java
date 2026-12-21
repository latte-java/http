/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import static org.testng.Assert.*;

public class HTTPResponseTrailersAPITest extends BaseTest {
  @Test
  public void no_trailers_initially() {
    HTTPResponse res = new HTTPResponse();
    assertTrue(res.getTrailers().isEmpty());
  }

  @Test
  public void set_then_get() {
    HTTPResponse res = new HTTPResponse();
    res.setTrailer("X-Checksum", "abc");
    assertEquals(res.getTrailers().get("x-checksum"), List.of("abc"));
  }

  @Test
  public void add_appends() {
    HTTPResponse res = new HTTPResponse();
    res.addTrailer("X-Stat", "1");
    res.addTrailer("X-Stat", "2");
    assertEquals(res.getTrailers().get("x-stat"), List.of("1", "2"));
  }

  @Test
  public void set_replaces() {
    HTTPResponse res = new HTTPResponse();
    res.addTrailer("X-Stat", "1");
    res.setTrailer("X-Stat", "2");
    assertEquals(res.getTrailers().get("x-stat"), List.of("2"));
  }

  @DataProvider
  public Object[][] forbiddenNames() {
    return new Object[][]{
        {"Content-Length"},
        {"Transfer-Encoding"},
        {"Host"},
        {"Authorization"},
        {"Set-Cookie"},
        {"Trailer"},
        {"TE"}
    };
  }

  @Test(dataProvider = "forbiddenNames")
  public void forbidden_name_throws(String name) {
    // Use case: A field that must not be sent as a trailer is rejected by both setters, with a message that names the
    // field and the section of the specification that limits trailers.
    // Spec: RFC 9110 §6.5.1.
    HTTPResponse res = new HTTPResponse();
    String message = "Header name [" + name + "] is forbidden as a trailer per RFC 9110 §6.5.1";
    var e = expectThrows(IllegalArgumentException.class, () -> res.setTrailer(name, "x"));
    assertEquals(e.getMessage(), message);
    e = expectThrows(IllegalArgumentException.class, () -> res.addTrailer(name, "x"));
    assertEquals(e.getMessage(), message);
    assertFalse(res.hasTrailers());
  }

  @Test
  public void invalid_trailer_throws() {
    // Use case: A trailer name that isn't a token, or a value that is null or contains a forbidden control character, is rejected
    // before anything is written, so it can't split the response or fail after the body is sent.
    String[][] cases = {
        {"X-Value", null, "The value of response trailer [X-Value] must not be null"},
        {"X-Value", "a\r\nInjected: yes", "Invalid character [0x0D] at index [1] in value of response trailer [X-Value]."},
        {"X-Value", "a\nInjected: yes", "Invalid character [0x0A] at index [1] in value of response trailer [X-Value]."},
        {"X-Value", "a\0b", "Invalid character [0x00] at index [1] in value of response trailer [X-Value]."},
        {"X-Value", "a\177b", "Invalid character [0x7F] at index [1] in value of response trailer [X-Value]."},
        {"X-Bad\r\nInjected", "a", "Invalid character [0x0D] at index [5] in response header name."},
        {"X Bad", "a", "Invalid character [0x20] at index [1] in response header name."},
        {"X-Bad:", "a", "Invalid character [0x3A] at index [5] in response header name."},
        {"", "a", "Response header name must not be empty."}
    };

    for (String[] c : cases) {
      HTTPResponse res = new HTTPResponse();
      var e = expectThrows(IllegalArgumentException.class, () -> res.setTrailer(c[0], c[1]));
      assertEquals(e.getMessage(), c[2]);
      e = expectThrows(IllegalArgumentException.class, () -> res.addTrailer(c[0], c[1]));
      assertEquals(e.getMessage(), c[2]);
      assertFalse(res.hasTrailers());
    }
  }

  @Test
  public void trailers_view_is_unmodifiable() {
    // Use case: The trailers returned to callers can't be changed, so validation in the setters can't be bypassed.
    HTTPResponse res = new HTTPResponse();
    res.setTrailer("X-Checksum", "abc");
    expectThrows(UnsupportedOperationException.class, () -> res.getTrailers().put("x-other", new ArrayList<>(List.of("a\r\nb"))));
    expectThrows(UnsupportedOperationException.class, () -> res.getTrailers().get("x-checksum").add("a\r\nb"));
    assertEquals(res.getTrailers(), Map.of("x-checksum", List.of("abc")));
  }

  @Test
  public void trailers_are_a_snapshot() {
    // Use case: The trailers returned to a caller are a copy taken at that moment. Trailers added or replaced
    // afterward don't appear in it, and a new call returns them.
    HTTPResponse res = new HTTPResponse();
    res.addTrailer("X-Stat", "1");
    res.setTrailer("X-Checksum", "abc");
    Map<String, List<String>> before = res.getTrailers();

    // Append a value, replace a value and add a new field.
    res.addTrailer("X-Stat", "2");
    res.setTrailer("X-Checksum", "def");
    res.addTrailer("X-Other", "z");

    assertEquals(before, Map.of("x-stat", List.of("1"), "x-checksum", List.of("abc")));
    assertEquals(res.getTrailers(),
        Map.of("x-stat", List.of("1", "2"), "x-checksum", List.of("def"), "x-other", List.of("z")));
  }
}
