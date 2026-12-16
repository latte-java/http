/*
 * Copyright (c) 2021-2025, FusionAuth, All Rights Reserved
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND,
 * either express or implied. See the License for the specific
 * language governing permissions and limitations under the License.
 */
package org.lattejava.http.tests.server;

import module java.base;
import module java.net.http;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.Cookie;

import static org.testng.Assert.*;

/**
 * @author Brian Pontarelli
 */
public class CookieTest extends BaseTest {
  @Test
  public void cookieInjection() throws Exception {
    HTTPHandler handler = (req, res) -> {
      assertNull(req.getCookie("injected"));

      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setStatus(200);
      res.getOutputStream().close();
    };

    try (HTTPServer ignore = makeServer("http", handler).start()) {
      URI uri = URI.create("http://localhost:4242/%0d%0aSet-Cookie:injected=true%0d%0a?client_id=foo");
      CookieManager cookieHandler = new CookieManager();
      try (var client = makeClient("http", cookieHandler)) {
        HttpRequest request = HttpRequest.newBuilder()
                                         .uri(uri)
                                         .GET()
                                         .build();

        var response = client.send(request, _ -> HttpResponse.BodySubscribers.discarding());
        assertEquals(response.statusCode(), 200);

        List<HttpCookie> cookies = cookieHandler.getCookieStore().get(uri);
        assertEquals(response.statusCode(), 200);
        assertNull(response.headers().firstValue("Set-Cookie").orElse(null));
        assertEquals(cookies.size(), 0);
      }
    }
  }

  @Test
  public void fromRequestHeader() {
    List<Cookie> cookies = Cookie.fromRequestHeader("foo=bar; baz=fred");
    assertEquals(cookies.size(), 2);
    assertEquals(cookies.get(0), new Cookie("foo", "bar"));
    assertEquals(cookies.get(1), new Cookie("baz", "fred"));

    cookies = Cookie.fromRequestHeader("foo=bar==; baz=fred==");
    assertEquals(cookies.size(), 2);
    assertEquals(cookies.get(0), new Cookie("foo", "bar=="));
    assertEquals(cookies.get(1), new Cookie("baz", "fred=="));

    // An empty value is legal (RFC 6265 section 4.1.1), so the cookie is kept with an empty-string value
    cookies = Cookie.fromRequestHeader("foo=; baz=");
    assertEquals(cookies, List.of(new Cookie("foo", ""), new Cookie("baz", "")));

    cookies = Cookie.fromRequestHeader("foo=");
    assertEquals(cookies, List.of(new Cookie("foo", "")));

    cookies = Cookie.fromRequestHeader("=");
    assertEquals(cookies.size(), 0);

    cookies = Cookie.fromRequestHeader("=bar");
    assertEquals(cookies.size(), 0);

    cookies = Cookie.fromRequestHeader(";");
    assertEquals(cookies.size(), 0);

    cookies = Cookie.fromRequestHeader(";;;;;");
    assertEquals(cookies.size(), 0);

    // A pair with no '=' is skipped and doesn't change the cookies around it
    cookies = Cookie.fromRequestHeader("foo; session=x");
    assertEquals(cookies, List.of(new Cookie("session", "x")));

    cookies = Cookie.fromRequestHeader("a=1; foo; bar; session=x");
    assertEquals(cookies, List.of(new Cookie("a", "1"), new Cookie("session", "x")));

    cookies = Cookie.fromRequestHeader("session=x; foo");
    assertEquals(cookies, List.of(new Cookie("session", "x")));

    cookies = Cookie.fromRequestHeader("foo;session=x");
    assertEquals(cookies, List.of(new Cookie("session", "x")));

    cookies = Cookie.fromRequestHeader("foo");
    assertEquals(cookies.size(), 0);
  }

  /**
   * RFC 6265 section 4.1.1: cookie-name is a token, which is at least one character, so a pair with an empty name is
   * outside the grammar.
   */
  @Test
  public void fromRequestHeader_emptyName() {
    // Use case: A pair with an empty name is skipped whether or not it has a value, and the cookies around it are kept.
    assertEquals(Cookie.fromRequestHeader("=value"), List.of());
    assertEquals(Cookie.fromRequestHeader("="), List.of());
    assertEquals(Cookie.fromRequestHeader("a=b; =value; =; session="),
        List.of(new Cookie("a", "b"), new Cookie("session", "")));
    assertEquals(Cookie.fromRequestHeader("a=b; ="), List.of(new Cookie("a", "b")));
  }

  /**
   * RFC 6265 section 4.1.1: cookie-value is {@code *cookie-octet}, zero or more octets, so {@code name=} is a valid
   * cookie-pair. A user agent sends a stored empty value back as {@code name=} (section 5.4).
   */
  @Test
  public void fromRequestHeader_emptyValue() {
    // Use case: A cookie sent with an empty value is kept with an empty-string value, never a null one, wherever it
    // sits in the header.
    List<Cookie> cookies = Cookie.fromRequestHeader("a=b; session=; theme=dark");
    assertEquals(cookies, List.of(new Cookie("a", "b"), new Cookie("session", ""), new Cookie("theme", "dark")));
    assertNotNull(cookies.get(1).value);

    // First in the header
    assertEquals(Cookie.fromRequestHeader("session=; a=b"), List.of(new Cookie("session", ""), new Cookie("a", "b")));

    // No space after the separator
    assertEquals(Cookie.fromRequestHeader("session=;a=b"), List.of(new Cookie("session", ""), new Cookie("a", "b")));
  }

  /**
   * RFC 6265 section 5.4: a user agent can send several cookies with the same name, ordered by path length and then
   * creation time, and any of them may have an empty value.
   */
  @Test
  public void fromRequestHeader_emptyValueDuplicateName() {
    // Use case: Cookies that share a name are all kept in the order sent when one of them has an empty value.
    assertEquals(Cookie.fromRequestHeader("session=; session=other"),
        List.of(new Cookie("session", ""), new Cookie("session", "other")));
    assertEquals(Cookie.fromRequestHeader("session=other; session="),
        List.of(new Cookie("session", "other"), new Cookie("session", "")));
  }

  /**
   * RFC 6265 section 4.2.1: cookie-string is {@code cookie-pair *( ";" SP cookie-pair )}, so the last pair has no
   * terminating semicolon and its empty value runs to the end of the header.
   */
  @Test
  public void fromRequestHeader_emptyValueLastPair() {
    // Use case: An empty-valued cookie at the end of the header is kept with an empty-string value, with or without a
    // terminating semicolon.
    assertEquals(Cookie.fromRequestHeader("a=b; session="), List.of(new Cookie("a", "b"), new Cookie("session", "")));
    assertEquals(Cookie.fromRequestHeader("a=b; session=;"), List.of(new Cookie("a", "b"), new Cookie("session", "")));
    assertEquals(Cookie.fromRequestHeader("session="), List.of(new Cookie("session", "")));
    assertNotNull(Cookie.fromRequestHeader("session=").getFirst().value);
  }

  @Test
  public void fromRequestHeader_leadingNamelessPair() {
    // Use case: A leading pair that has a value but no name is skipped, leaving only the named cookies that follow it.
    assertEquals(Cookie.fromRequestHeader("=value; session=x"), List.of(new Cookie("session", "x")));
    assertEquals(Cookie.fromRequestHeader("=value;session=x; theme=dark"),
        List.of(new Cookie("session", "x"), new Cookie("theme", "dark")));
  }

  /**
   * RFC 6265 section 4.1.1: a cookie-pair requires {@code =}, so a pair without one is outside the grammar.
   * RFC 6265bis has user agents send a cookie with an empty name as its bare value; this parser skips it.
   */
  @Test
  public void fromRequestHeader_pairWithoutEquals() {
    // Use case: A pair with no equals sign is skipped rather than becoming a cookie with an empty value, and the
    // empty-valued cookies around it are kept.
    assertEquals(Cookie.fromRequestHeader("foo"), List.of());
    assertEquals(Cookie.fromRequestHeader("foo; session="), List.of(new Cookie("session", "")));
    assertEquals(Cookie.fromRequestHeader("session=; foo"), List.of(new Cookie("session", "")));
    assertEquals(Cookie.fromRequestHeader("session=; foo; a=b"),
        List.of(new Cookie("session", ""), new Cookie("a", "b")));
  }

  /**
   * RFC 6265 section 4.1.1: cookie-value may be {@code DQUOTE *cookie-octet DQUOTE}, so {@code name=""} is a valid
   * cookie-pair whose value is empty between the quotes.
   */
  @Test
  public void fromRequestHeader_quotedEmptyValue() {
    // Use case: A quoted empty value parses without error and, like every quoted request value, keeps its quotes.
    assertEquals(Cookie.fromRequestHeader("session=\"\"; a=b"),
        List.of(new Cookie("session", "\"\""), new Cookie("a", "b")));
    assertEquals(Cookie.fromRequestHeader("a=b; session=\"\""),
        List.of(new Cookie("a", "b"), new Cookie("session", "\"\"")));

    // A non-empty quoted value and a lone quote behave the same way
    assertEquals(Cookie.fromRequestHeader("session=\"x\""), List.of(new Cookie("session", "\"x\"")));
    assertEquals(Cookie.fromRequestHeader("session=\"; a=b"),
        List.of(new Cookie("session", "\""), new Cookie("a", "b")));
  }

  /**
   * RFC 6265 section 4.1.1: whitespace is not a cookie-octet, so a value with whitespace is outside the grammar. The
   * parser does not repair it and returns the value as sent.
   */
  @Test
  public void fromRequestHeader_whitespaceOnlyValue() {
    // Use case: Whitespace inside a value is kept as sent, so a whitespace-only value is kept as that whitespace, the
    // same as the whitespace around a non-empty value.
    assertEquals(Cookie.fromRequestHeader("session= ; a=b"), List.of(new Cookie("session", " "), new Cookie("a", "b")));
    assertEquals(Cookie.fromRequestHeader("a=b; session= "), List.of(new Cookie("a", "b"), new Cookie("session", " ")));

    // Non-empty values are not trimmed either
    assertEquals(Cookie.fromRequestHeader("session= x ; a=b"),
        List.of(new Cookie("session", " x "), new Cookie("a", "b")));
  }

  @SuppressWarnings("ConstantConditions")
  @Test
  public void fromResponseHeader() {
    Cookie cookie = Cookie.fromResponseHeader("foo=bar; Path=/foo/bar; Domain=lattejava.org; Max-Age=1; Secure; HttpOnly; SameSite=Lax");
    assertEquals(cookie.domain, "lattejava.org");
    assertNull(cookie.expires);
    assertTrue(cookie.httpOnly);
    assertEquals((long) cookie.maxAge, 1L);
    assertEquals(cookie.name, "foo");
    assertEquals(cookie.path, "/foo/bar");
    assertEquals(cookie.sameSite, Cookie.SameSite.Lax);
    assertTrue(cookie.secure);
    assertEquals(cookie.value, "bar");

    cookie = Cookie.fromResponseHeader("foo=bar; Domain=lattejava.org; Expires=Wed, 21 Oct 2015 07:28:00 GMT; SameSite=None");
    assertEquals(cookie.domain, "lattejava.org");
    assertEquals(cookie.expires, ZonedDateTime.of(2015, 10, 21, 7, 28, 0, 0, ZoneOffset.UTC));
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertNull(cookie.path);
    assertEquals(cookie.sameSite, Cookie.SameSite.None);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "bar");

    cookie = Cookie.fromResponseHeader("     foo=bar;    \nDomain=lattejava.org;   \t Expires=Wed, 21 Oct 2015 07:28:00 GMT;      \rSameSite=None");
    assertEquals(cookie.domain, "lattejava.org");
    assertEquals(cookie.expires, ZonedDateTime.of(2015, 10, 21, 7, 28, 0, 0, ZoneOffset.UTC));
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertNull(cookie.path);
    assertEquals(cookie.sameSite, Cookie.SameSite.None);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "bar");

    // Base 64 encoded with padding
    cookie = Cookie.fromResponseHeader("foo=slkjsdoiuewljklk==");
    assertNull(cookie.domain);
    assertNull(cookie.expires);
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertNull(cookie.path);
    assertNull(cookie.sameSite);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "slkjsdoiuewljklk==");

    // Broken but parseable
    cookie = Cookie.fromResponseHeader("foo=bar;Domain=lattejava.org;Expires=Wed, 21 Oct 2015 07:28:00 GMT;SameSite=None");
    assertEquals(cookie.domain, "lattejava.org");
    assertEquals(cookie.expires, ZonedDateTime.of(2015, 10, 21, 7, 28, 0, 0, ZoneOffset.UTC));
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertNull(cookie.path);
    assertEquals(cookie.sameSite, Cookie.SameSite.None);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "bar");

    // Empty values
    cookie = Cookie.fromResponseHeader("foo=bar;Domain=;Expires=;SameSite=");
    assertEquals(cookie.domain, "");
    assertNull(cookie.expires);
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertNull(cookie.path);
    assertNull(cookie.sameSite);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "bar");

    // Quoted value, no other attributes
    // https://www.rfc-editor.org/rfc/rfc6265#section-4.1.1
    // cookie-value = *cookie-octet / ( DQUOTE *cookie-octet DQUOTE )
    cookie = Cookie.fromResponseHeader("foo=\"bar\";");
    assertNull(cookie.domain);
    assertNull(cookie.expires);
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertNull(cookie.path);
    assertNull(cookie.sameSite);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "bar");

    // Quoted value, additional attribute
    cookie = Cookie.fromResponseHeader("foo=\"bar\"; SameSite=");
    assertNull(cookie.domain);
    assertNull(cookie.expires);
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertNull(cookie.path);
    assertNull(cookie.sameSite);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "bar");

    // Missing closing quote
    // - This is not a valid value, but we are handling it anyway.
    cookie = Cookie.fromResponseHeader("foo=\"bar; SameSite=");
    assertNull(cookie.domain);
    assertNull(cookie.expires);
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertNull(cookie.path);
    assertNull(cookie.sameSite);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "bar");

    // Missing opening quote
    // - This is not a valid value, but we are handling it anyway.
    cookie = Cookie.fromResponseHeader("foo=bar\"; SameSite=");
    assertNull(cookie.domain);
    assertNull(cookie.expires);
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertNull(cookie.path);
    assertNull(cookie.sameSite);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "bar");

    // Broken attributes
    cookie = Cookie.fromResponseHeader("foo=bar;  =lattejava.org; =Wed, 21 Oct 2015 07:28:00 GMT; =1; =Lax");
    assertNull(cookie.domain);
    assertNull(cookie.expires);
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertNull(cookie.path);
    assertNull(cookie.sameSite);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "bar");

    // Empty value cookie
    cookie = Cookie.fromResponseHeader("a=");
    assertNull(cookie.domain);
    assertNull(cookie.expires);
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "a");
    assertNull(cookie.path);
    assertNull(cookie.sameSite);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "");

    // Empty value cookie
    cookie = Cookie.fromResponseHeader("a=; Max-Age=1");
    assertNull(cookie.domain);
    assertNull(cookie.expires);
    assertFalse(cookie.httpOnly);
    assertEquals((long) cookie.maxAge, 1L);
    assertEquals(cookie.name, "a");
    assertNull(cookie.path);
    assertNull(cookie.sameSite);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "");

    // Empty values
    // - Max-Age and Expires should never be empty
    cookie = Cookie.fromResponseHeader("foo=;Domain=;SameSite=");
    assertEquals(cookie.domain, "");
    assertNull(cookie.expires);
    assertFalse(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertNull(cookie.path);
    assertNull(cookie.sameSite);
    assertFalse(cookie.secure);
    assertEquals(cookie.value, "");

    // Null values
    cookie = Cookie.fromResponseHeader("foo;Domain;Expires;Max-Age;SameSite");
    assertNull(cookie);

    // Null values
    cookie = Cookie.fromResponseHeader("   =bar;  =lattejava.org; =Wed, 21 Oct 2015 07:28:00 GMT; =1; =Lax");
    assertNull(cookie);

    // Null values at the start
    cookie = Cookie.fromResponseHeader("=bar;=lattejava.org;Expires;Max-Age;SameSite");
    assertNull(cookie);

    // Borked cookie
    cookie = Cookie.fromResponseHeader("=;");
    assertNull(cookie);

    // Borked cookie
    cookie = Cookie.fromResponseHeader(";");
    assertNull(cookie);

    // Borked cookie
    cookie = Cookie.fromResponseHeader(";;;;;");
    assertNull(cookie);

    // Borked cookie
    cookie = Cookie.fromResponseHeader("");
    assertNull(cookie);

    // Borked cookie
    cookie = Cookie.fromResponseHeader("=");
    assertNull(cookie);

    // Borked cookie
    cookie = Cookie.fromResponseHeader("=a");
    assertNull(cookie);

    // Borked coookie, ending with a semicolon;
    cookie = Cookie.fromResponseHeader("foo=%2Fbar; Path=/; Secure; HTTPonly;");
    assertNull(cookie.domain);
    assertNull(cookie.expires);
    assertTrue(cookie.httpOnly);
    assertNull(cookie.maxAge);
    assertEquals(cookie.name, "foo");
    assertEquals(cookie.path, "/");
    assertNull(cookie.sameSite);
    assertTrue(cookie.secure);
    assertEquals(cookie.value, "%2Fbar");

    // additional attributes
    // - name and value
    cookie = Cookie.fromResponseHeader("foo=;utm=123");
    assertEquals(cookie.name, "foo");
    assertEquals(cookie.getAttribute("utm"), "123");

    // additional attributes
    // - name, sep but no value
    cookie = Cookie.fromResponseHeader("foo=;utm=");
    assertEquals(cookie.name, "foo");
    assertEquals(cookie.getAttribute("utm"), "");

    // additional attributes
    // - name only
    cookie = Cookie.fromResponseHeader("foo=;utm");
    assertEquals(cookie.name, "foo");
    assertEquals(cookie.getAttribute("utm"), "");

    // additional attributes
    // - multiple
    cookie = Cookie.fromResponseHeader("foo=;foo=bar;bar=baz;bing=boom");
    assertEquals(cookie.name, "foo");
    assertEquals(cookie.getAttribute("foo"), "bar");
    assertEquals(cookie.getAttribute("bar"), "baz");
    assertEquals(cookie.getAttribute("bing"), "boom");

    // has attribute
    cookie = Cookie.fromResponseHeader("foo=;foo=bar;bar=baz;bing=boom");
    assertTrue(cookie.hasAttribute("foo"));
    assertTrue(cookie.hasAttribute("bar"));
    assertTrue(cookie.hasAttribute("bing"));
    assertFalse(cookie.hasAttribute("booya"));
    assertFalse(cookie.hasAttribute("baz"));
    assertFalse(cookie.hasAttribute("boom"));
  }

  @Test
  public void fromResponseHeaderOpeningQuoteOnly() {
    // Use case: A value that is only an opening quote before the first attribute separator parses as an empty value
    // instead of failing.
    Cookie cookie = Cookie.fromResponseHeader("foo=\";");
    assertEquals(cookie.name, "foo");
    assertEquals(cookie.value, "");

    // The attributes that follow are still read.
    cookie = Cookie.fromResponseHeader("foo=\"; Path=/");
    assertEquals(cookie.name, "foo");
    assertEquals(cookie.value, "");
    assertEquals(cookie.path, "/");
  }

  @Test
  public void fromResponseHeaderSameSiteCaseInsensitive() {
    // Use case: SameSite values are matched case-insensitively and an unknown value leaves SameSite unset.
    assertEquals(Cookie.fromResponseHeader("foo=bar; SameSite=lax").sameSite, Cookie.SameSite.Lax);
    assertEquals(Cookie.fromResponseHeader("foo=bar; SameSite=STRICT").sameSite, Cookie.SameSite.Strict);
    assertEquals(Cookie.fromResponseHeader("foo=bar; SameSite=nOnE").sameSite, Cookie.SameSite.None);
    assertNull(Cookie.fromResponseHeader("foo=bar; SameSite=bogus").sameSite);
  }

  @Test
  public void fromResponseHeaderSecureIsOnlyAFlag() {
    // Use case: The Secure attribute sets the flag without landing in the generic attributes, so the parsed cookie
    // equals one built with the flag set.
    var parsed = Cookie.fromResponseHeader("foo=bar; Secure");
    assertTrue(parsed.secure);
    assertFalse(parsed.hasAttribute("Secure"));

    var built = new Cookie("foo", "bar");
    built.secure = true;
    assertEquals(parsed, built);
  }

  @Test(dataProvider = "schemes")
  public void roundTripMultiple(String scheme) throws Exception {
    HTTPHandler handler = (req, res) -> {
      assertEquals(req.getPath(), "/api/system/version");
      assertEquals(req.getCookie("request").value, "request-value");
      assertEquals(req.getCookie("request-2").value, "request-value-2");

      res.addCookie(new Cookie("response", "response-value").with(c -> c.setSameSite(Cookie.SameSite.Lax)));
      res.addCookie(new Cookie("response-2", "response-value-2").with(c -> c.setMaxAge(42L)));
      res.setStatus(200);
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (HTTPServer ignore = makeServer(scheme, handler, instrumenter).start()) {
      URI uri = makeURI(scheme, "");
      CookieManager cookieHandler = new CookieManager();
      try (var client = makeClient(scheme, cookieHandler)) {
        var response = client.send(
            HttpRequest.newBuilder().uri(uri).header(HTTPValues.Headers.Cookie, "request=request-value").header(HTTPValues.Headers.Cookie, "request-2=request-value-2").header(HTTPValues.Headers.ContentType, "application/json").GET().build(),
            _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
        );

        List<HttpCookie> cookies = cookieHandler.getCookieStore().get(uri);
        assertEquals(response.statusCode(), 200);
        assertEquals(cookies.size(), 2);
        assertEquals(cookies.stream().filter(c -> c.getName().equals("response")).findFirst().orElseThrow().getValue(), "response-value");
        assertEquals(cookies.stream().filter(c -> c.getName().equals("response-2")).findFirst().orElseThrow().getValue(), "response-value-2");
        assertTrue(response.headers().allValues("Set-Cookie").contains("response=response-value; SameSite=Lax"));
        assertTrue(response.headers().allValues("Set-Cookie").contains("response-2=response-value-2; Max-Age=42"));
      }
    }
  }

  @Test
  public void roundTripMultipleHTTP2() throws Exception {
    HTTPHandler handler = (req, res) -> {
      assertEquals(req.getCookie("request").value, "request-value");

      res.addCookie(new Cookie("response", "response-value").with(c -> c.setSameSite(Cookie.SameSite.Lax)));
      res.addCookie(new Cookie("response-2", "response-value-2").with(c -> c.setMaxAge(42L)));
      res.setStatus(200);
    };

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
    try (HTTPServer server = makeServer("https", handler, listener).start()) {
      URI uri = URI.create("https://local.lattejava.org:" + server.getActualPort() + "/");
      CookieManager cookieHandler = new CookieManager();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      try (var client = HttpClient.newBuilder().sslContext(sslContext).cookieHandler(cookieHandler).version(HttpClient.Version.HTTP_2).build()) {
        var response = client.send(
            HttpRequest.newBuilder().uri(uri).header(HTTPValues.Headers.Cookie, "request=request-value").GET().build(),
            HttpResponse.BodyHandlers.discarding());

        assertEquals(response.statusCode(), 200);
        assertEquals(response.version(), HttpClient.Version.HTTP_2);
        assertTrue(response.headers().allValues("set-cookie").contains("response=response-value; SameSite=Lax"));
        assertTrue(response.headers().allValues("set-cookie").contains("response-2=response-value-2; Max-Age=42"));

        List<HttpCookie> cookies = cookieHandler.getCookieStore().get(uri);
        assertEquals(cookies.size(), 2);
        assertEquals(cookies.stream().filter(c -> c.getName().equals("response")).findFirst().orElseThrow().getValue(), "response-value");
        assertEquals(cookies.stream().filter(c -> c.getName().equals("response-2")).findFirst().orElseThrow().getValue(), "response-value-2");
      }
    }
  }

  @Test(dataProvider = "schemes")
  public void roundTripSingle(String scheme) throws Exception {
    HTTPHandler handler = (req, res) -> {
      assertEquals(req.getPath(), "/api/system/version");
      assertEquals(req.getCookie("request").value, "request-value");

      res.addCookie(new Cookie("response", "response-value").with(c -> c.setSameSite(Cookie.SameSite.Lax)));
      res.setStatus(200);
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (HTTPServer ignore = makeServer(scheme, handler, instrumenter).start()) {
      URI uri = makeURI(scheme, "");
      CookieManager cookieHandler = new CookieManager();
      try (var client = makeClient(scheme, cookieHandler)) {
        var response = client.send(
            HttpRequest.newBuilder().uri(uri).header(HTTPValues.Headers.Cookie, "request=request-value").header(HTTPValues.Headers.ContentType, "application/json").GET().build(),
            _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
        );

        List<HttpCookie> cookies = cookieHandler.getCookieStore().get(uri);
        assertEquals(response.statusCode(), 200);
        assertEquals(cookies.size(), 1);
        assertEquals(cookies.getFirst().getName(), "response");
        assertEquals(cookies.getFirst().getValue(), "response-value");
        assertEquals(response.headers().firstValue("Set-Cookie").orElse(null), "response=response-value; SameSite=Lax");
      }
    }
  }

  @Test
  public void roundTripSingleHTTP2() throws Exception {
    HTTPHandler handler = (req, res) -> {
      assertEquals(req.getCookie("request").value, "request-value");

      res.addCookie(new Cookie("response", "response-value").with(c -> {
        c.setHttpOnly(true);
        c.setMaxAge(3600L);
        c.setPath("/");
        c.setSameSite(Cookie.SameSite.Lax);
        c.setSecure(true);
      }));
      res.setStatus(200);
    };

    var certChain = new java.security.cert.Certificate[]{certificate, intermediateCertificate};
    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0, certChain, keyPair.getPrivate());
    try (HTTPServer server = makeServer("https", handler, listener).start()) {
      URI uri = URI.create("https://local.lattejava.org:" + server.getActualPort() + "/");
      CookieManager cookieHandler = new CookieManager();
      var sslContext = SecurityTools.clientContext(rootCertificate);
      try (var client = HttpClient.newBuilder().sslContext(sslContext).cookieHandler(cookieHandler).version(HttpClient.Version.HTTP_2).build()) {
        var response = client.send(
            HttpRequest.newBuilder().uri(uri).header(HTTPValues.Headers.Cookie, "request=request-value").GET().build(),
            HttpResponse.BodyHandlers.discarding());

        assertEquals(response.statusCode(), 200);
        assertEquals(response.version(), HttpClient.Version.HTTP_2);
        // Attribute rendering order is fixed by Cookie.toResponseHeader(): Domain, Expires, HttpOnly, Max-Age, Path, SameSite, Secure.
        assertEquals(response.headers().firstValue("set-cookie").orElse(null),
            "response=response-value; HttpOnly; Max-Age=3600; Path=/; SameSite=Lax; Secure");

        List<HttpCookie> cookies = cookieHandler.getCookieStore().get(uri);
        assertEquals(cookies.size(), 1);
        assertEquals(cookies.getFirst().getName(), "response");
        assertEquals(cookies.getFirst().getValue(), "response-value");
      }
    }
  }

  @Test
  public void toRequestHeader() {
    assertEquals(new Cookie("foo", "bar").toRequestHeader(), "foo=bar");
  }
}
