/*
 * Copyright (c) 2022-2025, FusionAuth, All Rights Reserved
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
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.Cookie;

import static org.testng.Assert.*;

/**
 * Tests the HTTPRequest.
 *
 * @author Brian Pontarelli
 */
public class HTTPRequestTest {
  @Test
  public void acceptEncoding() {
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "foo, bar  , baz");
    assertEquals(request.getAcceptEncodings(), List.of("foo", "bar", "baz"));
  }

  @DataProvider
  public Object[][] undecodableContentTypes() {
    return new Object[][]{
        // Unknown charset.
        {"text/plain; charset=bogus"},
        // Illegal charset name.
        {"text/plain; charset=bad/name"},
    };
  }

  @Test(dataProvider = "undecodableContentTypes")
  public void content_type_that_cannot_be_decoded_is_bad_request(String contentType) {
    // Use case: A Content-Type with an unusable charset is rejected as a 400 when the header is set.
    var request = new HTTPRequest();
    var e = expectThrows(BadRequestException.class, () -> request.setHeader(HTTPValues.Headers.ContentType, contentType));
    assertEquals(e.getStatus(), 400);
  }

  @DataProvider
  public Object[][] multipartWithoutBoundary() {
    return new Object[][]{
        // No boundary parameter.
        {"multipart/form-data"},
        // An empty boundary parameter.
        {"multipart/form-data; boundary="},
    };
  }

  @Test(dataProvider = "multipartWithoutBoundary")
  public void multipart_without_boundary_is_bad_request_only_when_parsed(String contentType) {
    // Use case: A multipart Content-Type with no usable boundary is accepted as a header, and is rejected as a 400 only
    // when the body is parsed as form data.
    var request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentType, contentType);
    assertTrue(request.isMultipart());

    var e = expectThrows(BadRequestException.class, request::getFormData);
    assertEquals(e.getStatus(), 400);
  }

  @Test
  public void content_type_charset_and_boundary_are_decoded() {
    // Use case: A known charset and a multipart boundary are decoded from the Content-Type.
    var request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.ContentType, "multipart/form-data; boundary=abc; charset=ISO-8859-1");
    assertEquals(request.getCharacterEncoding(), StandardCharsets.ISO_8859_1);
    assertEquals(request.getMultipartBoundary(), "abc");
    assertTrue(request.isMultipart());
  }

  @Test
  public void acceptEncoding_invalidQValue() {
    // Use case: an Accept-Encoding weight that is not a valid qvalue is ignored, so it neither rules a coding out nor moves
    // it ahead of the others.
    HTTPRequest request = new HTTPRequest();

    // Not a number, which must not rule out a response with no content coding
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip, identity;q=NaN");
    assertEquals(request.getAcceptEncodings(), List.of("gzip", "identity"));
    assertTrue(request.isIdentityEncodingAcceptable());

    // Negative
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "deflate, gzip;q=-1");
    assertEquals(request.getAcceptEncodings(), List.of("deflate", "gzip"));

    // Above one
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "deflate, br;q=5, gzip;q=Infinity");
    assertEquals(request.getAcceptEncodings(), List.of("deflate", "br", "gzip"));
  }

  @Test
  public void acceptEncoding_multipleHeaderLines() {
    // Use case: Accept-Encoding sent on more than one header line is one list, ordered by weight across all the lines.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip;q=0.5, br;q=0.2");
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "deflate");
    assertEquals(request.getAcceptEncodings(), List.of("deflate", "gzip", "br"));
  }

  @Test
  public void acceptEncoding_multipleHeaderLines_equalWeights() {
    // Use case: encodings with the same weight stay in the order sent, counting the header lines in the order they arrived.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip;q=0.5, br");
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "deflate;Q=0.5, zstd");
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "identity;q=0.5");
    assertEquals(request.getAcceptEncodings(), List.of("br", "zstd", "gzip", "deflate", "identity"));
  }

  @Test
  public void acceptEncoding_notAcceptable() {
    // Use case: a coding with a weight of zero is not acceptable to the client and is left out.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip;q=0, deflate, br;q=0.000");
    assertEquals(request.getAcceptEncodings(), List.of("deflate"));

    // An empty value means the client wants no content coding
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "");
    assertEquals(request.getAcceptEncodings(), List.of());
  }

  @Test
  public void acceptEncoding_removeHeader() {
    // Use case: removing Accept-Encoding values leaves the encodings from the values that remain.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip");
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "deflate");
    request.removeHeader(HTTPValues.Headers.AcceptEncoding, "gzip");
    assertEquals(request.getAcceptEncodings(), List.of("deflate"));

    request.removeHeader(HTTPValues.Headers.AcceptEncoding);
    assertEquals(request.getAcceptEncodings(), List.of());
  }

  @Test
  public void acceptEncoding_setHeaderReplaces() {
    // Use case: setting Accept-Encoding replaces the encodings from the header's earlier values.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip");
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "deflate");
    assertEquals(request.getAcceptEncodings(), List.of("deflate"));

    request.setHeaders(HTTPValues.Headers.AcceptEncoding, "br;q=0.5", "gzip");
    assertEquals(request.getAcceptEncodings(), List.of("gzip", "br"));

    request.setHeaders(HTTPValues.Headers.AcceptEncoding, List.of("deflate", "gzip;q=0.5"));
    assertEquals(request.getAcceptEncodings(), List.of("deflate", "gzip"));

    request.setHeaders(HTTPValues.Headers.AcceptEncoding, List.of());
    assertEquals(request.getAcceptEncodings(), List.of());

    request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip");
    request.setHeaders(Map.of(HTTPValues.Headers.ContentType, List.of("text/plain")));
    assertEquals(request.getAcceptEncodings(), List.of());
  }

  @Test
  public void acceptEncoding_wildcard() {
    // Use case: the wildcard stands for the encodings the server supports that the header doesn't name.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "*");
    assertEquals(request.getAcceptEncodings(), List.of("gzip", "deflate", "*"));

    // An encoding named with a lower weight keeps its own place
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "deflate;q=0.5, *");
    assertEquals(request.getAcceptEncodings(), List.of("gzip", "*", "deflate"));

    // An encoding named as not acceptable is not matched by the wildcard
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "*, GZIP;q=0");
    assertEquals(request.getAcceptEncodings(), List.of("deflate", "*"));

    // The same across header lines
    request.setHeaders(HTTPValues.Headers.AcceptEncoding, "deflate;q=0", "*;q=0.5");
    assertEquals(request.getAcceptEncodings(), List.of("gzip", "*"));

    // A wildcard that is not acceptable adds nothing
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "br, *;q=0");
    assertEquals(request.getAcceptEncodings(), List.of("br"));
  }

  @Test
  public void acceptEncoding_xGzip() {
    // Use case: the x-gzip alias in Accept-Encoding means gzip, so accepting it offers gzip and refusing it keeps the
    // wildcard from standing for gzip.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "X-Gzip, deflate;q=0.5");
    assertEquals(request.getAcceptEncodings(), List.of("gzip", "deflate"));

    // Refused under its alias, on the same line as the wildcard and on another line
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "*, x-gzip;q=0");
    assertEquals(request.getAcceptEncodings(), List.of("deflate", "*"));

    request.setHeaders(HTTPValues.Headers.AcceptEncoding, "x-gzip;q=0", "*");
    assertEquals(request.getAcceptEncodings(), List.of("deflate", "*"));

    // Accepted under its alias, so the wildcard doesn't add gzip a second time
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "*, x-gzip;q=0.5");
    assertEquals(request.getAcceptEncodings(), List.of("deflate", "*", "gzip"));
  }

  @Test
  public void acceptEncoding_conflictingDuplicates() {
    // Use case: a coding the header both accepts and refuses is acceptable, and the same rule applies to gzip, identity
    // and the wildcard, in either order and across header lines.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip, gzip;q=0");
    assertEquals(request.getAcceptEncodings(), List.of("gzip"));
    assertTrue(request.isIdentityEncodingAcceptable());

    // Identity
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "identity, identity;q=0");
    assertEquals(request.getAcceptEncodings(), List.of("identity"));
    assertTrue(request.isIdentityEncodingAcceptable());

    request.setHeaders(HTTPValues.Headers.AcceptEncoding, "gzip, identity;q=0", "identity;q=0.5");
    assertEquals(request.getAcceptEncodings(), List.of("gzip", "identity"));
    assertTrue(request.isIdentityEncodingAcceptable());

    // The wildcard
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "br, *;q=0, *");
    assertEquals(request.getAcceptEncodings(), List.of("br", "gzip", "deflate", "*"));
    assertTrue(request.isIdentityEncodingAcceptable());

    // A coding the wildcard would otherwise stand for
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "*, gzip;q=0, gzip;q=0.5");
    assertEquals(request.getAcceptEncodings(), List.of("deflate", "*", "gzip"));

    // An alias and the coding it stands for
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "x-gzip;q=0, gzip");
    assertEquals(request.getAcceptEncodings(), List.of("gzip"));
  }

  @Test
  public void acceptEncoding_identityNotAcceptable() {
    // Use case: the client can rule out a response with no content coding, by name or with the wildcard.
    HTTPRequest request = new HTTPRequest();
    assertTrue(request.isIdentityEncodingAcceptable());

    request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip, deflate;q=0");
    assertTrue(request.isIdentityEncodingAcceptable());

    request.setHeader(HTTPValues.Headers.AcceptEncoding, "gzip, Identity;q=0");
    assertFalse(request.isIdentityEncodingAcceptable());
    assertEquals(request.getAcceptEncodings(), List.of("gzip"));

    request.setHeader(HTTPValues.Headers.AcceptEncoding, "gzip, *;q=0");
    assertFalse(request.isIdentityEncodingAcceptable());

    // Naming identity as acceptable wins over the wildcard
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "gzip, identity;q=0.5, *;q=0");
    assertTrue(request.isIdentityEncodingAcceptable());

    // Across header lines
    request.setHeaders(HTTPValues.Headers.AcceptEncoding, "gzip", "identity;q=0");
    assertFalse(request.isIdentityEncodingAcceptable());

    request.removeHeader(HTTPValues.Headers.AcceptEncoding);
    assertTrue(request.isIdentityEncodingAcceptable());
  }

  @Test
  public void acceptEncoding_identityNotAcceptable_directChanges() {
    // Use case: replacing the accept-encodings directly, or adding identity to them, makes a response with no content
    // coding acceptable again after the header ruled it out.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip, identity;q=0");
    assertFalse(request.isIdentityEncodingAcceptable());

    // Adding some other encoding changes nothing
    request.addAcceptEncoding("deflate");
    request.addAcceptEncodings(List.of("br"));
    assertFalse(request.isIdentityEncodingAcceptable());

    // Replacing the list drops everything the header said
    request.setAcceptEncodings(List.of("gzip"));
    assertTrue(request.isIdentityEncodingAcceptable());

    // Adding identity by name, one at a time or in a list
    request.setHeader(HTTPValues.Headers.AcceptEncoding, "gzip, identity;q=0");
    request.addAcceptEncoding("Identity");
    assertTrue(request.isIdentityEncodingAcceptable());

    request.setHeader(HTTPValues.Headers.AcceptEncoding, "gzip, *;q=0");
    request.addAcceptEncodings(List.of("br", "identity"));
    assertTrue(request.isIdentityEncodingAcceptable());

    // The header rules it out again the next time it changes
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "deflate");
    assertFalse(request.isIdentityEncodingAcceptable());
  }

  @Test
  public void acceptLanguage_excludedWithWildcard() {
    // Use case: the client accepts any language except the ones it gave a weight of zero.
    //     Result: no locales, so the preferred locale is the server's default.
    //
    // The excluded languages are not kept, so when the server's default is one of them it is still returned. The request
    // can't pick a replacement because it doesn't know which locales the application has. If this matters, the fix is to
    // expose the excluded languages so the application can choose, and this test is the one to change.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "*, fr;q=0, de;q=0");
    assertEquals(request.getLocales(), List.of());
    assertEquals(request.getLocale(), Locale.getDefault());
  }

  @Test
  public void acceptLanguage_invalidHeaderLine() {
    // Use case: an Accept-Language header line that can't be parsed doesn't discard the locales from the other lines.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "en");
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "fr_bad;q=0.7");
    assertEquals(request.getLocales(), List.of(Locale.forLanguageTag("en")));
  }

  @Test
  public void acceptLanguage_multipleHeaderLines() {
    // Use case: Accept-Language sent on more than one header line is one list, ordered by weight across all the lines.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "en;q=0.5, de;q=0.2");
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "fr;q=0.9");
    assertEquals(request.getLocales(), List.of(Locale.forLanguageTag("fr"), Locale.forLanguageTag("en"), Locale.forLanguageTag("de")));
    assertEquals(request.getLocale(), Locale.forLanguageTag("fr"));
  }

  @Test
  public void acceptLanguage_multipleHeaderLines_equalWeights() {
    // Use case: languages with the same weight stay in the order sent, counting the header lines in the order they arrived.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "en;q=0.5, fr");
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "de;Q=0.5, es");
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "it;q=0.5");
    assertEquals(request.getLocales(), List.of(Locale.forLanguageTag("fr"), Locale.forLanguageTag("es"), Locale.forLanguageTag("en"),
        Locale.forLanguageTag("de"), Locale.forLanguageTag("it")));
  }

  @Test
  public void acceptLanguage_notAcceptable() {
    // Use case: a language with a weight of zero is not acceptable to the client, and the wildcard range names no locale.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "fr;q=0, en, *;q=0.5");
    assertEquals(request.getLocales(), List.of(Locale.forLanguageTag("en")));

    request.setHeader(HTTPValues.Headers.AcceptLanguage, "*");
    assertEquals(request.getLocales(), List.of());
    assertEquals(request.getLocale(), Locale.getDefault());
  }

  @Test
  public void acceptLanguage_removeHeader() {
    // Use case: removing Accept-Language values leaves the locales from the values that remain.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "en");
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "fr");
    request.removeHeader(HTTPValues.Headers.AcceptLanguage, "en");
    assertEquals(request.getLocales(), List.of(Locale.forLanguageTag("fr")));

    request.removeHeader(HTTPValues.Headers.AcceptLanguage);
    assertEquals(request.getLocales(), List.of());
  }

  @Test
  public void acceptLanguage_setHeaderReplaces() {
    // Use case: setting Accept-Language replaces the locales from the header's earlier values.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "en");
    request.setHeader(HTTPValues.Headers.AcceptLanguage, "fr");
    assertEquals(request.getLocales(), List.of(Locale.forLanguageTag("fr")));

    request.setHeaders(HTTPValues.Headers.AcceptLanguage, "de;q=0.5", "en");
    assertEquals(request.getLocales(), List.of(Locale.forLanguageTag("en"), Locale.forLanguageTag("de")));

    request.setHeaders(HTTPValues.Headers.AcceptLanguage, List.of("fr", "en;q=0.5"));
    assertEquals(request.getLocales(), List.of(Locale.forLanguageTag("fr"), Locale.forLanguageTag("en")));

    request.setHeaders(HTTPValues.Headers.AcceptLanguage, List.of());
    assertEquals(request.getLocales(), List.of());

    request.addHeader(HTTPValues.Headers.AcceptLanguage, "en");
    request.setHeaders(Map.of(HTTPValues.Headers.ContentType, List.of("text/plain")));
    assertEquals(request.getLocales(), List.of());
  }

  @Test
  public void contentEncoding_multipleHeaderLines() {
    // Use case: Content-Encoding sent on more than one header line is one list, in the order the codings were applied.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.ContentEncoding, "deflate");
    request.addHeader(HTTPValues.Headers.ContentEncoding, "x-gzip, , deflate");
    assertEquals(request.getContentEncodings(), List.of("deflate", "gzip", "deflate"));
  }

  @Test
  public void contentEncoding_removeHeader() {
    // Use case: removing Content-Encoding values leaves the codings from the values that remain.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.ContentEncoding, "deflate");
    request.addHeader(HTTPValues.Headers.ContentEncoding, "gzip");
    request.removeHeader(HTTPValues.Headers.ContentEncoding, "deflate");
    assertEquals(request.getContentEncodings(), List.of("gzip"));

    request.removeHeader(HTTPValues.Headers.ContentEncoding);
    assertEquals(request.getContentEncodings(), List.of());
  }

  @Test
  public void contentEncoding_setHeaderReplaces() {
    // Use case: setting Content-Encoding replaces the codings from the header's earlier values.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.ContentEncoding, "deflate");
    request.setHeader(HTTPValues.Headers.ContentEncoding, "gzip");
    assertEquals(request.getContentEncodings(), List.of("gzip"));

    request.setHeaders(HTTPValues.Headers.ContentEncoding, "deflate", "gzip");
    assertEquals(request.getContentEncodings(), List.of("deflate", "gzip"));

    request.setHeaders(HTTPValues.Headers.ContentEncoding, List.of("gzip", "deflate"));
    assertEquals(request.getContentEncodings(), List.of("gzip", "deflate"));

    request.setHeaders(HTTPValues.Headers.ContentEncoding, List.of());
    assertEquals(request.getContentEncodings(), List.of());

    request.addHeader(HTTPValues.Headers.ContentEncoding, "gzip");
    request.setHeaders(Map.of(HTTPValues.Headers.ContentType, List.of("text/plain")));
    assertEquals(request.getContentEncodings(), List.of());
  }

  @Test
  public void decodedHeaders_directChangesLastUntilTheHeaderChanges() {
    // Use case: locales and encodings added or set directly are kept alongside the ones from the header, and are discarded
    // the next time that header is added, set or removed.
    HTTPRequest request = new HTTPRequest();

    // Direct additions follow the values decoded from the header
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip");
    request.addAcceptEncoding("br");
    request.addAcceptEncodings(List.of("zstd"));
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "en");
    request.addLocales(Locale.forLanguageTag("fr"));
    request.addLocales(List.of(Locale.forLanguageTag("de")));
    request.addHeader(HTTPValues.Headers.ContentEncoding, "gzip");
    request.addContentEncoding("deflate");
    request.addContentEncodings(List.of("br"));
    assertEquals(request.getAcceptEncodings(), List.of("gzip", "br", "zstd"));
    assertEquals(request.getLocales(), List.of(Locale.forLanguageTag("en"), Locale.forLanguageTag("fr"), Locale.forLanguageTag("de")));
    assertEquals(request.getLocale(), Locale.forLanguageTag("en"));
    assertEquals(request.getContentEncodings(), List.of("gzip", "deflate", "br"));

    // An unrelated header leaves them alone
    request.addHeader(HTTPValues.Headers.ContentType, "text/plain");
    assertEquals(request.getAcceptEncodings(), List.of("gzip", "br", "zstd"));
    assertEquals(request.getLocales(), List.of(Locale.forLanguageTag("en"), Locale.forLanguageTag("fr"), Locale.forLanguageTag("de")));
    assertEquals(request.getContentEncodings(), List.of("gzip", "deflate", "br"));

    // Setting the lists directly replaces what the header decoded to, without the header having been read first
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "deflate");
    request.setAcceptEncodings(List.of("br"));
    request.addHeader(HTTPValues.Headers.ContentEncoding, "deflate");
    request.setContentEncodings(List.of("br"));
    assertEquals(request.getAcceptEncodings(), List.of("br"));
    assertEquals(request.getContentEncodings(), List.of("br"));

    // Adding to each header discards the direct changes
    request.addHeader(HTTPValues.Headers.AcceptEncoding, "identity");
    request.addHeader(HTTPValues.Headers.AcceptLanguage, "es");
    request.addHeader(HTTPValues.Headers.ContentEncoding, "gzip");
    assertEquals(request.getAcceptEncodings(), List.of("gzip", "deflate", "identity"));
    assertEquals(request.getLocales(), List.of(Locale.forLanguageTag("en"), Locale.forLanguageTag("es")));
    assertEquals(request.getContentEncodings(), List.of("gzip", "deflate", "gzip"));

    // Removing each header discards them too
    request.addAcceptEncoding("br");
    request.addLocales(Locale.forLanguageTag("fr"));
    request.addContentEncoding("br");
    request.removeHeader(HTTPValues.Headers.AcceptEncoding);
    request.removeHeader(HTTPValues.Headers.AcceptLanguage);
    request.removeHeader(HTTPValues.Headers.ContentEncoding);
    assertEquals(request.getAcceptEncodings(), List.of());
    assertEquals(request.getLocales(), List.of());
    assertEquals(request.getContentEncodings(), List.of());
  }

  @Test(timeOut = 10_000)
  public void decodedHeaders_manyHeaderLinesDecodeInLinearTime() {
    // Use case: a request with thousands of Accept-Encoding, Accept-Language and Content-Encoding header lines is decoded in
    // time proportional to the number of lines. Decoding every line again for each line added takes minutes and times out.
    int lines = 20_000;
    HTTPRequest request = new HTTPRequest();
    for (int i = 0; i < lines; i++) {
      request.addHeader(HTTPValues.Headers.AcceptEncoding, "gzip");
      request.addHeader(HTTPValues.Headers.AcceptLanguage, "en;q=0.5");
      request.addHeader(HTTPValues.Headers.ContentEncoding, "gzip");
    }

    assertEquals(request.getAcceptEncodings().size(), lines);
    assertEquals(request.getLocales().size(), lines);
    assertEquals(request.getLocale(), Locale.forLanguageTag("en"));
    assertEquals(request.getContentEncodings().size(), lines);
  }

  @Test
  public void cookies_addCookiesReplaces() {
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "session=first; session=second");
    request.addCookies(new Cookie("session", "added"));
    assertEquals(request.getCookie("session").value, "added");
    assertEquals(request.getCookies("session").size(), 1);
  }

  @Test
  public void cookies_addHeaderAfterAddCookiesKeepsTheAddedCookieFirst() {
    // Use case: A Cookie header added after addCookies with the same cookie name appends to that name, so the cookie
    // from addCookies stays first and the Cookie header holds only the header value.
    HTTPRequest request = new HTTPRequest();
    request.addCookies(new Cookie("session", "added"));
    request.addHeader(HTTPValues.Headers.Cookie, "session=header; theme=dark");
    assertEquals(request.getCookie("session").value, "added");
    assertEquals(request.getCookies("session"),
        List.of(new Cookie("session", "added"), new Cookie("session", "header")));
    assertEquals(request.getCookies(), List.of(new Cookie("session", "added"), new Cookie("theme", "dark")));
    assertEquals(request.getHeaders(HTTPValues.Headers.Cookie), List.of("session=header; theme=dark"));
  }

  @Test
  public void cookies_deleteCookieRemovesEveryCookieWithTheName() {
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "session=first; theme=dark; session=second");
    request.deleteCookie("session");
    assertNull(request.getCookie("session"));
    assertEquals(request.getCookies("session"), List.of());
    assertEquals(request.getCookies(), List.of(new Cookie("theme", "dark")));
  }

  @Test
  public void cookies_duplicateNameAcrossHeaders() {
    // HTTP/2 clients may split cookies across several Cookie header fields.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "session=first; theme=dark");
    request.addHeader(HTTPValues.Headers.Cookie, "session=second");
    assertEquals(request.getCookie("session").value, "first");
    assertEquals(request.getCookies("session"), List.of(new Cookie("session", "first"), new Cookie("session", "second")));
  }

  @Test
  public void cookies_duplicateNameFirstWins() {
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "session=first; theme=dark; session=second");
    assertEquals(request.getCookie("session").value, "first");
    assertEquals(request.getCookies("session"), List.of(new Cookie("session", "first"), new Cookie("session", "second")));
    assertEquals(request.getCookies("missing"), List.of());

    // One per name, in the order the names first appeared.
    assertEquals(request.getCookies(), List.of(new Cookie("session", "first"), new Cookie("theme", "dark")));
  }

  /**
   * RFC 6265 section 4.1.1 allows an empty cookie-value, so a cookie sent as {@code name=} was sent and is not the
   * same as a missing cookie.
   */
  @Test
  public void cookies_emptyValue() {
    // Use case: A cookie sent with an empty value is returned with an empty-string value, so the handler can tell it
    // apart from a cookie that wasn't sent.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "theme=dark; session=");
    assertNotNull(request.getCookie("session"));
    assertEquals(request.getCookie("session").value, "");
    assertEquals(request.getCookies("session"), List.of(new Cookie("session", "")));
    assertEquals(request.getCookies(), List.of(new Cookie("theme", "dark"), new Cookie("session", "")));
    assertNull(request.getCookie("missing"));
  }

  @Test
  public void cookies_emptyValueDuplicateNameAcrossHeaders() {
    // Use case: An empty-valued cookie in an earlier Cookie header stays first when a later header repeats its name.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "session=");
    request.addHeader(HTTPValues.Headers.Cookie, "session=other");
    assertEquals(request.getCookie("session").value, "");
    assertEquals(request.getCookies("session"), List.of(new Cookie("session", ""), new Cookie("session", "other")));
  }

  @Test
  public void cookies_emptyValueDuplicateNameFirstWins() {
    // Use case: When the first of two cookies with the same name has an empty value, it is still the one returned for
    // that name, and both are returned in the order sent.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "session=; session=other");
    assertEquals(request.getCookie("session").value, "");
    assertEquals(request.getCookies("session"), List.of(new Cookie("session", ""), new Cookie("session", "other")));
    assertEquals(request.getCookies(), List.of(new Cookie("session", "")));
  }

  @Test
  public void cookies_headerNameIsCaseInsensitive() {
    // Use case: Setting or removing values of the Cookie header keeps the cookies in sync whatever the case of the
    // header name.
    HTTPRequest request = new HTTPRequest();
    request.addHeader("cOOkie", "session=first; theme=dark");
    assertEquals(request.getCookies(), List.of(new Cookie("session", "first"), new Cookie("theme", "dark")));

    // Set a single value.
    request.setHeader("COOKIE", "session=second");
    assertEquals(request.getCookies(), List.of(new Cookie("session", "second")));

    // Set several values.
    request.setHeaders("cookie", "a=1", "b=2");
    assertEquals(request.getCookies(), List.of(new Cookie("a", "1"), new Cookie("b", "2")));

    // Set a collection of values.
    request.setHeaders("CoOkIe", List.of("c=3", "d=4"));
    assertEquals(request.getCookies(), List.of(new Cookie("c", "3"), new Cookie("d", "4")));

    // Replace every header.
    request.setHeaders(Map.of("COOKIE", List.of("e=5", "f=6")));
    assertEquals(request.getCookies(), List.of(new Cookie("e", "5"), new Cookie("f", "6")));
    assertEquals(request.getHeaders(HTTPValues.Headers.Cookie), List.of("e=5", "f=6"));

    // Remove one of the values.
    request.removeHeader("cOOKIE", "e=5");
    assertEquals(request.getCookies(), List.of(new Cookie("f", "6")));
    assertEquals(request.getHeaders(HTTPValues.Headers.Cookie), List.of("f=6"));
  }

  @Test
  public void cookies_removeHeaderClears() {
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "session=first; theme=dark");
    request.removeHeader("COOKIE");
    assertEquals(request.getCookies(), List.of());
    assertNull(request.getHeader(HTTPValues.Headers.Cookie));
  }

  @Test
  public void cookies_removeHeaderValueKeepsTheRest() {
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "session=first");
    request.addHeader(HTTPValues.Headers.Cookie, "theme=dark");
    request.removeHeader(HTTPValues.Headers.Cookie, "session=first");
    assertEquals(request.getCookies(), List.of(new Cookie("theme", "dark")));
  }

  @Test
  public void cookies_removeHeaderValueNotPresentKeepsCookieChanges() {
    // Use case: Removing a Cookie header value that isn't present changes nothing, so a deleted cookie stays deleted,
    // an added cookie stays, and the header values are untouched.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "session=first");
    request.addHeader(HTTPValues.Headers.Cookie, "theme=dark");
    request.deleteCookie("session");
    request.addCookies(new Cookie("added", "value"));

    request.removeHeader(HTTPValues.Headers.Cookie, "missing=value");
    assertNull(request.getCookie("session"));
    assertEquals(request.getCookies(), List.of(new Cookie("theme", "dark"), new Cookie("added", "value")));
    assertEquals(request.getHeaders(HTTPValues.Headers.Cookie), List.of("session=first", "theme=dark"));
  }

  @Test
  public void cookies_setHeaderDiscardsAddedCookies() {
    // Use case: Setting the Cookie header discards cookies added with addCookies, for each of the set overloads.
    HTTPRequest request = new HTTPRequest();

    // Set a single value.
    request.addCookies(new Cookie("added", "value"));
    request.setHeader(HTTPValues.Headers.Cookie, "session=first");
    assertNull(request.getCookie("added"));
    assertEquals(request.getCookies(), List.of(new Cookie("session", "first")));

    // Set several values.
    request.addCookies(new Cookie("added", "value"));
    request.setHeaders(HTTPValues.Headers.Cookie, "a=1", "b=2");
    assertNull(request.getCookie("added"));
    assertEquals(request.getCookies(), List.of(new Cookie("a", "1"), new Cookie("b", "2")));

    // Set a collection of values.
    request.addCookies(List.of(new Cookie("added", "value")));
    request.setHeaders(HTTPValues.Headers.Cookie, List.of("c=3"));
    assertNull(request.getCookie("added"));
    assertEquals(request.getCookies(), List.of(new Cookie("c", "3")));

    // Replace every header.
    request.addCookies(new Cookie("added", "value"));
    request.setHeaders(Map.of(HTTPValues.Headers.Cookie, List.of("d=4")));
    assertNull(request.getCookie("added"));
    assertEquals(request.getCookies(), List.of(new Cookie("d", "4")));
  }

  @Test
  public void cookies_setHeaderReplaces() {
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "session=first; theme=dark");
    request.setHeader(HTTPValues.Headers.Cookie, "session=second");
    assertEquals(request.getCookies(), List.of(new Cookie("session", "second")));

    request.setHeaders(HTTPValues.Headers.Cookie, "a=1", "b=2");
    assertEquals(request.getCookies(), List.of(new Cookie("a", "1"), new Cookie("b", "2")));

    request.setHeaders(HTTPValues.Headers.Cookie, List.of("c=3"));
    assertEquals(request.getCookies(), List.of(new Cookie("c", "3")));

    request.setHeaders(Map.of(HTTPValues.Headers.ContentType, List.of("text/plain")));
    assertEquals(request.getCookies(), List.of());
  }

  @Test
  public void cookies_setHeadersMapReplaces() {
    // Use case: Replacing every header with a Map that has a Cookie entry replaces the request's cookies with the ones
    // in that entry, across all of its values.
    HTTPRequest request = new HTTPRequest();
    request.addHeader(HTTPValues.Headers.Cookie, "session=first; theme=dark");

    request.setHeaders(Map.of(
        HTTPValues.Headers.ContentType, List.of("text/plain"),
        HTTPValues.Headers.Cookie, List.of("session=second; a=1", "session=third")
    ));
    assertEquals(request.getCookies(), List.of(new Cookie("session", "second"), new Cookie("a", "1")));
    assertEquals(request.getCookies("session"),
        List.of(new Cookie("session", "second"), new Cookie("session", "third")));
    assertNull(request.getCookie("theme"));
    assertEquals(request.getHeaders(HTTPValues.Headers.Cookie), List.of("session=second; a=1", "session=third"));
  }

  @Test
  public void decodeHeaders() {
    HTTPRequest request = new HTTPRequest();
    request.setHeader("coNTent-LENGTH", "42");
    request.setHeader("coNTent-type", "multipart/form-data; boundary=--foobarbaz");
    assertTrue(request.isMultipart());
    assertEquals(request.getMultipartBoundary(), "--foobarbaz");
    assertEquals(request.getContentLength(), (Long) 42L);
    Assert.assertNull(request.getCharacterEncoding());

    // Explicit UTF8
    request.setHeader("coNTent-type", "text/html; charset=UTF-8");
    assertEquals(request.getCharacterEncoding(), StandardCharsets.UTF_8);

    // Explicit ISO 8859 1
    request.setHeader("Content-Type", "text/html; charset=ISO-8859-1");
    assertEquals(request.getCharacterEncoding(), StandardCharsets.ISO_8859_1);

    // Test encoding type w/ and w/out charset for form encoding
    request.setHeader("content-type", "application/x-www-form-urlencoded");
    Assert.assertFalse(request.isMultipart());
    assertEquals(request.getContentLength(), (Long) 42L);
    Assert.assertNull(request.getCharacterEncoding());

    // Explicit UTF8
    request.setHeader("content-type", "application/x-www-form-urlencoded; charset=UTF-8");
    Assert.assertFalse(request.isMultipart());
    assertEquals(request.getContentLength(), (Long) 42L);
    assertEquals(request.getCharacterEncoding(), StandardCharsets.UTF_8);

    // Explicit ISO 8859 1
    request.setHeader("content-type", "application/x-www-form-urlencoded; charset=ISO-8859-1");
    Assert.assertFalse(request.isMultipart());
    assertEquals(request.getContentLength(), (Long) 42L);
    assertEquals(request.getCharacterEncoding(), StandardCharsets.ISO_8859_1);
  }

  @Test
  public void getBaseURL() {
    // Use case 1: missing X-Forwarded-Port, infer it from https
    assertBaseURL("https://acme.com",
        "X-Forwarded-Host", "acme.com",
        "X-Forwarded-Proto", "https");

    // Use case 2: Set a port on the Host, we will use that.
    assertBaseURL("https://acme.com:8192",
        "X-Forwarded-Host", "acme.com:8192",
        "X-Forwarded-Proto", "https");

    // Use case 3: Set port from the X-Forwarded-Port header
    assertBaseURL("https://acme.com",
        "X-Forwarded-Host", "acme.com",
        "X-Forwarded-Port", "443",
        "X-Forwarded-Proto", "https");

    // Use case 4: Set port from the X-Forwarded-Port header, non-standard
    assertBaseURL("https://acme.com:8192",
        "X-Forwarded-Host", "acme.com",
        "X-Forwarded-Port", "8192",
        "X-Forwarded-Proto", "https");

    // Use case 5: Missing X-Forwarded-Proto header, cannot infer 443
    assertBaseURL("http://acme.com:8080",
        "X-Forwarded-Host", "acme.com");

    // Use case 6: Malformed X-Forwarded-Host header, so it is ignored and the host and port of the connection are used.
    assertBaseURL("https://localhost:8080",
        "X-Forwarded-Host", "acme.com:##",
        "X-Forwarded-Proto", "https");

    // Use case 7: Missing X-Forwarded-Host
    assertBaseURL("https://localhost:8080",
        "X-Forwarded-Proto", "https");

    // Use case 8: http and port 80
    assertBaseURL("https://localhost",
        request -> request.setPort(80),
        "X-Forwarded-Proto", "https");

    // Use case 9: https and port 80
    assertBaseURL("http://localhost",
        request -> {
          request.setPort(80);
          request.setScheme("https");
        },
        "X-Forwarded-Proto", "http");
  }

  @Test(dataProvider = "ignoredForwardedHosts")
  public void getBaseURL_ignoredForwardedHost(String forwardedHost) {
    // Use case: An X-Forwarded-Host that is not a host with an optional port is ignored, so the host comes from the
    // connection. The forwarded scheme and port still apply as they do without a forwarded host, and the raw header
    // stays readable.
    assertBaseURL("http://localhost:8080",
        "X-Forwarded-Host", forwardedHost);
    assertBaseURL("https://localhost:8080",
        "X-Forwarded-Host", forwardedHost,
        "X-Forwarded-Proto", "https");
    assertBaseURL("http://localhost:8443",
        "X-Forwarded-Host", forwardedHost,
        "X-Forwarded-Port", "8443");
    assertBaseURL("https://localhost",
        "X-Forwarded-Host", forwardedHost,
        "X-Forwarded-Port", "443",
        "X-Forwarded-Proto", "https");

    HTTPRequest request = new HTTPRequest();
    request.setHost("localhost");
    request.setHeader(HTTPValues.Headers.XForwardedHost, forwardedHost);
    assertEquals(request.getHost(), "localhost");
    assertEquals(request.getHeader(HTTPValues.Headers.XForwardedHost), forwardedHost);
  }

  @DataProvider
  public Object[][] ignoredForwardedHosts() {
    return new Object[][]{
        // User information and a path
        {"acme.com@evil.example/x"},
        // A port that is not a number
        {"acme.com:##"},
        // An IPv6 address without square brackets
        {"::1"},
        // A list whose first entry is not a host
        {"acme.com/x, example.com"},
        // An empty value
        {""}
    };
  }

  @Test
  public void getPortIgnoresInvalidForwardedPort() {
    // Use case: An X-Forwarded-Port value that isn't a valid port number is ignored, so the port and base URL come
    // from the connection instead of throwing.
    for (String invalid : List.of("abc", "", "+443", "-1", "0", "65536", "99999999999", "44 3")) {
      HTTPRequest request = new HTTPRequest();
      request.setScheme("http");
      request.setHost("localhost");
      request.setPort(8080);
      request.setHeader(HTTPValues.Headers.XForwardedPort, invalid);
      assertEquals(request.getPort(), 8080, invalid);
      assertEquals(request.getBaseURL(), "http://localhost:8080", invalid);
    }

    // The boundaries of the valid range are still honored.
    HTTPRequest request = new HTTPRequest();
    request.setPort(8080);
    request.setHeader(HTTPValues.Headers.XForwardedPort, "1");
    assertEquals(request.getPort(), 1);
    request.setHeader(HTTPValues.Headers.XForwardedPort, "65535");
    assertEquals(request.getPort(), 65535);
  }

  @Test
  public void getHost() {
    // Single host
    assertGetHost("acme.com", "acme.com");

    // Single host with port
    assertGetHost("acme.com:42", "acme.com");

    // Multiple hosts
    assertGetHost("acme.com, example.com", "acme.com");

    // Multiple hosts with spacing
    assertGetHost("acme.com ,  example.com ", "acme.com");

    // Multiple hosts with spacing and ports
    assertGetHost("acme.com:41 ,  example.com:42 ", "acme.com");

    // IPv6 address in square brackets, with and without a port
    assertGetHost("[2001:db8::1]", "[2001:db8::1]");
    assertGetHost("[2001:db8::1]:8443", "[2001:db8::1]");
  }

  @Test
  public void getIPAddress() {
    // Single IP
    assertGetIPAddress("192.168.1.1", "192.168.1.1");

    // Multiple IPs
    assertGetIPAddress("192.168.1.1, 192.168.1.2", "192.168.1.1");

    // Multiple IPs with spacing
    assertGetIPAddress("192.168.1.1 ,  192.168.1.2 ", "192.168.1.1");
  }

  @Test
  public void getReconstructedURL() {
    // Path only, no query string
    HTTPRequest request = new HTTPRequest();
    request.setScheme("https");
    request.setHost("acme.com");
    request.setPort(443);
    request.setPath("/foo/bar");
    assertEquals(request.getReconstructedURL(), "https://acme.com/foo/bar");

    // Path plus query string
    HTTPRequest withQuery = new HTTPRequest();
    withQuery.setScheme("https");
    withQuery.setHost("acme.com");
    withQuery.setPort(443);
    withQuery.setPath("/foo/bar?a=1&b=2");
    assertEquals(withQuery.getReconstructedURL(), "https://acme.com/foo/bar?a=1&b=2");

    // Empty query string produces no trailing question mark
    HTTPRequest emptyQuery = new HTTPRequest();
    emptyQuery.setScheme("https");
    emptyQuery.setHost("acme.com");
    emptyQuery.setPort(443);
    emptyQuery.setPath("/foo/bar?");
    assertEquals(emptyQuery.getReconstructedURL(), "https://acme.com/foo/bar");

    // Default path when none is set
    HTTPRequest root = new HTTPRequest();
    root.setScheme("http");
    root.setHost("acme.com");
    root.setPort(80);
    assertEquals(root.getReconstructedURL(), "http://acme.com/");

    // Non-default port is included
    HTTPRequest custom = new HTTPRequest();
    custom.setScheme("http");
    custom.setHost("acme.com");
    custom.setPort(8080);
    custom.setPath("/path?x=y");
    assertEquals(custom.getReconstructedURL(), "http://acme.com:8080/path?x=y");

    // Proxy headers are honored
    HTTPRequest proxied = new HTTPRequest();
    proxied.setScheme("http");
    proxied.setHost("internal");
    proxied.setPort(8080);
    proxied.setPath("/dashboard?tab=main");
    proxied.setHeader(HTTPValues.Headers.XForwardedProto, "https");
    proxied.setHeader(HTTPValues.Headers.XForwardedHost, "acme.com");
    proxied.setHeader(HTTPValues.Headers.XForwardedPort, "443");
    assertEquals(proxied.getReconstructedURL(), "https://acme.com/dashboard?tab=main");

    // Invalid scheme propagates the IllegalArgumentException from getBaseURL()
    HTTPRequest bad = new HTTPRequest();
    bad.setScheme("ftp");
    bad.setHost("acme.com");
    bad.setPort(21);
    bad.setPath("/file");
    expectThrows(IllegalArgumentException.class, bad::getReconstructedURL);
  }

  @Test
  public void hostHeaderPortHandling() {
    // positive cases
    assertURLs("http", "myhost", "myhost", 80, "http://myhost");
    assertURLs("https", "myhost", "myhost", 443, "https://myhost");
    assertURLs("http", "myhost:80", "myhost", 80, "http://myhost");
    assertURLs("https", "myhost:80", "myhost", 80, "https://myhost:80");
    assertURLs("http", "myhost:443", "myhost", 443, "http://myhost:443");
    assertURLs("https", "myhost:443", "myhost", 443, "https://myhost");
    assertURLs("http", "myhost:9011", "myhost", 9011, "http://myhost:9011");
    assertURLs("https", "myhost:9011", "myhost", 9011, "https://myhost:9011");
    // negative cases
    assertURLs("http", "myhost:abc", "myhost", -1, "http://myhost");
    assertURLs("https", "myhost:abc", "myhost", -1, "https://myhost");
    assertURLs("https", "otherhost:abc  ", "otherhost", -1, "https://otherhost");
  }

  @Test
  public void path_isNotPercentDecoded() {
    // Use case: a percent-encoded path is stored and returned as given, while the query string is still decoded.
    //
    // Decoding the path is currently up to the caller. A helper would be useful, but the existing pattern on this class
    // is getX() for the processed value and getRawX() for the raw one (getHost/getRawHost, getPort/getRawPort). Following
    // it means getPath() returns the decoded path and a new getRawPath() returns this value, which is a breaking change.
    // If that break is ever made, this test is the one that changes.
    HTTPRequest request = new HTTPRequest();

    // Encoded space, encoded slash, and encoded non-ASCII all stay encoded
    request.setPath("/caf%C3%A9/a%2Fb/hello%20world");
    assertEquals(request.getPath(), "/caf%C3%A9/a%2Fb/hello%20world");

    // A plus is literal in a path and is not turned into a space
    request.setPath("/a+b");
    assertEquals(request.getPath(), "/a+b");

    // The path stays encoded when a query string is split off, and the query string parameters are decoded
    request.setPath("/caf%C3%A9?name=hello%20world");
    assertEquals(request.getPath(), "/caf%C3%A9");
    assertEquals(request.getQueryString(), "name=hello%20world");
    assertEquals(request.getURLParameters(), Map.of("name", List.of("hello world")));

    // The reconstructed URL is built on the encoded path
    request.setScheme("https");
    request.addHeader("Host", "example.com");
    assertEquals(request.getReconstructedURL(), "https://example.com/caf%C3%A9?name=hello%20world");
  }

  @Test
  public void queryString() {
    HTTPRequest request = new HTTPRequest();
    request.setPath("/path?name=value");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of("name", List.of("value")));

    request.setPath("/path?name=value&name1=value1");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of("name", List.of("value"), "name1", List.of("value1")));

    request.setPath("/path?name+space=value+space&name1+space=value1+space");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of("name space", List.of("value space"), "name1 space", List.of("value1 space")));

    request.setPath("/path?name");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of());

    request.setPath("/path?name==");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of("name", List.of("=")));

    request.setPath("/path?==");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of());

    request.setPath("/path?==name=value");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of("name", List.of("value")));

    request.setPath("/path?name=a=b=c");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of("name", List.of("a=b=c")));

    request.setPath("/path?name&&");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of());

    request.setPath("/path?name=&");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of("name", List.of("")));

    request.setPath("/path?name=%26&");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of("name", List.of("&")));

    request.setPath("/path?name%3D=%26&");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of("name=", List.of("&")));

    request.setPath("/path?name=");
    assertEquals(request.getPath(), "/path");
    assertEquals(request.getURLParameters(), Map.of("name", List.of("")));
  }

  private void assertBaseURL(String expected, Consumer<HTTPRequest> consumer, String... headers) {
    HTTPRequest request = new HTTPRequest();

    request.setScheme("http");
    request.setHost("localhost");
    request.setPort(8080);

    if (consumer != null) {
      consumer.accept(request);
    }

    if (headers.length % 2 != 0) {
      fail("You need to provide pairs.");
    }

    for (int i = 0; i < headers.length; i = i + 2) {
      request.setHeader(headers[i], headers[i + 1]);
    }

    assertEquals(request.getBaseURL(), expected);
  }

  private void assertBaseURL(String expected, String... headers) {
    assertBaseURL(expected, null, headers);
  }

  private void assertGetHost(String header, @SuppressWarnings("SameParameterValue") String expected) {
    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.XForwardedHost, header);
    assertEquals(request.getHost(), expected);
  }

  private void assertGetIPAddress(String header, @SuppressWarnings("SameParameterValue") String expected) {
    HTTPRequest request = new HTTPRequest();
    request.setHeader(HTTPValues.Headers.XForwardedFor, header);
    assertEquals(request.getIPAddress(), expected);
  }

  private void assertURLs(String scheme, String source, String host, int port, String baseURL) {
    HTTPRequest request = new HTTPRequest();
    request.setScheme(scheme);
    request.addHeader(HTTPValues.Headers.HostLower, source);
    assertEquals(request.getHost(), host);
    assertEquals(request.getPort(), port);
    assertEquals(request.getBaseURL(), baseURL);
  }
}
