/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.server.internal.*;

import static org.testng.Assert.*;

/**
 * Tests the request checks that HTTP/1.1 and HTTP/2 share.
 */
public class HTTPRequestValidatorTest extends BaseTest {
  @DataProvider
  public Object[][] contentEncodings() {
    return new Object[][]{
        // Content-Encoding header lines, the coding reported as unsupported
        {List.of(), null},
        {List.of(""), null},
        {List.of("gzip"), null},
        {List.of("deflate"), null},
        {List.of("GZIP"), null},
        {List.of("Deflate"), null},
        {List.of("x-gzip"), null},
        {List.of("X-GZip"), null},
        {List.of("gzip, deflate"), null},
        {List.of("deflate,gzip"), null},
        {List.of("gzip, , deflate"), null},
        {List.of("gzip", "deflate"), null},
        {List.of("br"), "br"},
        {List.of("BR"), "BR"},
        {List.of("identity"), "identity"},
        {List.of("compress"), "compress"},
        {List.of("gzipped"), "gzipped"},
        {List.of("gzip;q=1"), "gzip;q=1"},
        {List.of("br, gzip"), "br"},
        {List.of("gzip, br"), "br"},
        {List.of("gzip, br, deflate"), "br"},
        {List.of("zstd, br"), "zstd"},
        {List.of("gzip", "br"), "br"},
        {List.of("zstd", "gzip"), "zstd"}
    };
  }

  @Test(dataProvider = "contentEncodings")
  public void findUnsupportedContentEncoding(List<String> headerLines, String expected) {
    // Use case: The first content coding that is not one the server decodes is reported as it was sent, wherever it
    // is in the list and whichever header line it is on. A request that names only supported codings, in any letter
    // case, or names none, has nothing to report.
    HTTPRequest request = new HTTPRequest();
    for (String headerLine : headerLines) {
      request.addHeader(HTTPValues.Headers.ContentEncoding, headerLine);
    }

    assertEquals(HTTPRequestValidator.findUnsupportedContentEncoding(request), expected);
  }
}
