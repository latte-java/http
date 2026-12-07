/*
 * Copyright (c) 2026, FusionAuth, All Rights Reserved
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

import static org.testng.Assert.*;

/**
 * Tests the public contract for HEAD handling on HTTPRequest and via a full HTTP request.
 *
 * @author Brian Pontarelli
 */
public class HeadRequestContractTest extends BaseTest {
  @Test
  public void endToEnd_handlerRewritesMethodToGET_bodyStillSuppressed() throws Exception {
    // Use case: A handler that rewrites a HEAD to GET to reuse its GET logic still has the body dropped, with the
    // headers a GET would produce.
    HTTPHandler handler = (req, res) -> {
      req.setMethod(HTTPMethod.GET);
      byte[] body = "Hello World".getBytes(StandardCharsets.UTF_8);
      res.setStatus(200);
      res.setHeader("X-Effective-Method", req.getMethod().name());
      res.setHeader("X-Was-Head", Boolean.toString(req.isHeadRequest()));
      res.setContentLength(body.length);
      res.getOutputStream().write(body);
    };

    try (HTTPServer ignore = makeServer("http", handler).start();
         HttpClient client = HttpClient.newBuilder().connectTimeout(ClientTimeout).build()) {

      HttpRequest request = HttpRequest.newBuilder()
                                       .uri(URI.create("http://localhost:4242/"))
                                       .timeout(ClientTimeout)
                                       .method("HEAD", HttpRequest.BodyPublishers.noBody())
                                       .build();

      // Send two requests so a body leaked by the first would corrupt the second on the reused connection.
      for (int i = 0; i < 2; i++) {
        HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());

        assertEquals(response.statusCode(), 200);
        assertEquals(response.headers().firstValue("X-Effective-Method").orElseThrow(), "GET");
        assertEquals(response.headers().firstValue("X-Was-Head").orElseThrow(), "true");
        assertEquals(response.headers().firstValue("Content-Length").orElseThrow(), "11");
        assertEquals(response.body(), "");
      }
    }
  }

  @Test
  public void endToEnd_handlerSeesHEADMethod() throws Exception {
    // Use case: The handler observes the HEAD method as sent, on both getMethod() and isHeadRequest().
    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      res.setHeader("X-Effective-Method", req.getMethod().name());
      res.setHeader("X-Was-Head", Boolean.toString(req.isHeadRequest()));
    };

    try (HTTPServer ignore = makeServer("http", handler).start();
         HttpClient client = HttpClient.newBuilder().connectTimeout(ClientTimeout).build()) {

      HttpRequest request = HttpRequest.newBuilder()
                                       .uri(URI.create("http://localhost:4242/"))
                                       .timeout(ClientTimeout)
                                       .method("HEAD", HttpRequest.BodyPublishers.noBody())
                                       .build();

      HttpResponse<Void> response = client.send(request, HttpResponse.BodyHandlers.discarding());

      assertEquals(response.statusCode(), 200);
      assertEquals(response.headers().firstValue("X-Effective-Method").orElseThrow(), "HEAD",
          "Handler must observe getMethod() == HEAD because the server does not rewrite the method.");
      assertEquals(response.headers().firstValue("X-Was-Head").orElseThrow(), "true",
          "Handler must observe isHeadRequest() == true because originalMethod captured HEAD.");
    }
  }

  @Test
  public void isHeadRequest_trueForHEAD() {
    // Use case: A HEAD request reports HEAD as its method and reports itself as HEAD.
    HTTPRequest request = new HTTPRequest();
    request.setMethod(HTTPMethod.HEAD);
    assertTrue(request.isHeadRequest());
    assertEquals(request.getMethod(), HTTPMethod.HEAD);
  }

  @Test
  public void isHeadRequest_falseByDefault() {
    // Use case: A request with no method set does not report itself as HEAD.
    HTTPRequest request = new HTTPRequest();
    assertFalse(request.isHeadRequest(), "A freshly created HTTPRequest must not report itself as HEAD.");
  }

  @Test
  public void isHeadRequest_falseForOtherMethodsRewrittenToGET() {
    // Use case: Rewriting the method of a request that did not arrive as HEAD never makes it report as HEAD.
    HTTPRequest request = new HTTPRequest();
    request.setMethod(HTTPMethod.POST);
    request.setMethod(HTTPMethod.GET);
    assertFalse(request.isHeadRequest(), "A non-HEAD method cannot become HEAD through a later setMethod call.");
  }

  @Test
  public void isHeadRequest_falseForPlainGET() {
    // Use case: A GET does not report itself as HEAD.
    HTTPRequest request = new HTTPRequest();
    request.setMethod(HTTPMethod.GET);
    assertFalse(request.isHeadRequest(), "A plain GET must never report as HEAD.");
  }

  @Test
  public void isHeadRequest_trueAfterHEADThenGETRewrite() {
    // Use case: A caller that rewrites a HEAD to GET changes the effective method while the request still reports as
    // HEAD.
    HTTPRequest request = new HTTPRequest();
    request.setMethod(HTTPMethod.HEAD);
    request.setMethod(HTTPMethod.GET);

    assertTrue(request.isHeadRequest(), "After a HEAD->GET rewrite isHeadRequest() must remain true.");
    assertEquals(request.getMethod(), HTTPMethod.GET, "getMethod() must return the effective method (GET).");
  }
}
