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
import module org.lattejava.http;
import module org.testng;

import static org.testng.Assert.*;

/**
 * Tests the public contract for HEAD handling on HTTPRequest.
 *
 * @author Brian Pontarelli
 */
public class HeadRequestContractTest extends BaseTest {
  @Test
  public void isHeadRequest_falseAfterHEADRewrittenToGET() {
    // Use case: The HEAD check follows the current method, so a request whose method is changed away from HEAD no
    // longer reports as HEAD.
    HTTPRequest request = new HTTPRequest();
    request.setMethod(HTTPMethod.HEAD);
    request.setMethod(HTTPMethod.GET);

    assertFalse(request.isHeadRequest(), "isHeadRequest() must follow the current method.");
    assertEquals(request.getMethod(), HTTPMethod.GET);
  }

  @Test
  public void isHeadRequest_falseByDefault() {
    // Use case: A request with no method set does not report itself as HEAD.
    HTTPRequest request = new HTTPRequest();
    assertFalse(request.isHeadRequest(), "A freshly created HTTPRequest must not report itself as HEAD.");
  }

  @Test
  public void isHeadRequest_falseForPlainGET() {
    // Use case: A GET does not report itself as HEAD.
    HTTPRequest request = new HTTPRequest();
    request.setMethod(HTTPMethod.GET);
    assertFalse(request.isHeadRequest(), "A plain GET must never report as HEAD.");
  }

  @Test
  public void isHeadRequest_trueForHEAD() {
    // Use case: A HEAD request reports HEAD as its method and reports itself as HEAD.
    HTTPRequest request = new HTTPRequest();
    request.setMethod(HTTPMethod.HEAD);
    assertTrue(request.isHeadRequest());
    assertEquals(request.getMethod(), HTTPMethod.HEAD);
  }
}
