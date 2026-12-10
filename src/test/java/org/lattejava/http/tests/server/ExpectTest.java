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
import module java.net.http;
import module org.lattejava.http;
import module org.testng;

import java.time.Duration;

import static org.testng.Assert.*;

/**
 * Tests the HTTP server response to 'Expect: 100 Continue'.
 *
 * @author Brian Pontarelli
 */
public class ExpectTest extends BaseTest {
  public static final String ExpectedResponse = "{\"version\":\"42\"}";

  public static final String RequestBody = "{\"message\":\"Hello World\"";

  @DataProvider
  public Object[][] schemesAndValidators() {
    return new Object[][]{
        // Scheme, whether a custom validator replaces the default
        {"http", true},
        {"http", false},
        {"https", true},
        {"https", false}
    };
  }

  @Test(dataProvider = "schemesAndValidators")
  public void expect(String scheme, boolean custom) throws Exception {
    // Use case: A request carrying the continue expectation is passed to the configured validator before the body is
    // sent, and once approved the handler reads the body and responds.
    HTTPHandler handler = (req, res) -> {
      println("Handling");
      assertEquals(req.getHeader(HTTPValues.Headers.ContentType), "application/json"); // Mixed case

      try {
        println("Reading");
        byte[] body = req.getInputStream().readAllBytes();
        assertEquals(new String(body), RequestBody);
      } catch (IOException e) {
        fail("Unable to parse body", e);
      }

      println("Done");
      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setHeader("Content-Length", "16");
      res.setStatus(200);

      try {
        println("Writing");
        OutputStream outputStream = res.getOutputStream();
        outputStream.write(ExpectedResponse.getBytes());
        outputStream.close();
      } catch (IOException e) {
        throw new RuntimeException(e);
      }
    };

    AtomicBoolean validated = new AtomicBoolean(false);
    ExpectValidator customValidator = (req, res) -> {
      println("Validating");
      validated.set(true);
      assertEquals(req.getContentType(), "application/json");
      assertEquals((long) req.getContentLength(), RequestBody.length());
      res.setStatus(100);
      res.setStatusMessage("Continue");
    };

    // The default validator is wrapped so the test can see that it ran.
    ExpectValidator defaultValidator = new AlwaysContinueExpectValidator();
    ExpectValidator expectValidator = custom
        ? customValidator
        : (req, res) -> {
          validated.set(true);
          defaultValidator.validate(req, res);
        };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (HTTPServer ignore = makeServer(scheme, handler, instrumenter, expectValidator).start(); var client = makeClient(scheme, null)) {
      URI uri = makeURI(scheme, "");
      var response = client.send(
          HttpRequest.newBuilder().uri(uri).header(HTTPValues.Headers.ContentType, "application/json").expectContinue(true).POST(HttpRequest.BodyPublishers.ofString(RequestBody)).build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), ExpectedResponse);
      assertTrue(validated.get());
    }
  }

  @Test(dataProvider = "schemes")
  public void expectReject(String scheme) throws Exception {
    HTTPHandler handler = (_, _) -> fail("Should not have been called");

    ExpectValidator validator = (req, res) -> {
      println("Validating");
      assertEquals(req.getContentType(), "application/json");
      assertEquals((long) req.getContentLength(), RequestBody.length());
      res.setStatus(417);
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (HTTPServer ignore = makeServer(scheme, handler, instrumenter, validator).start(); var client = makeClient(scheme, null)) {
      URI uri = makeURI(scheme, "");
      var response = client.send(
          HttpRequest.newBuilder().uri(uri).header(HTTPValues.Headers.ContentType, "application/json").expectContinue(true).POST(HttpRequest.BodyPublishers.ofString(RequestBody)).build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );

      assertEquals(response.statusCode(), 417);
      assertEquals(response.body(), "");
    }
  }

  // The JDK HttpClient treats "Expect" as a restricted header (only permits expectContinue(true) which sends "100-continue"), so we
  // use a raw socket to send an arbitrary Expect value and verify the server rejects it with 417 per RFC 9110 §10.1.1.
  @Test
  public void expect_other_value_returns_417() throws Exception {
    AtomicBoolean handlerCalled = new AtomicBoolean(false);
    HTTPHandler handler = (req, res) -> {
      handlerCalled.set(true);
      res.setStatus(200);
    };

    try (HTTPServer ignored = makeServer("http", handler).withSendDateHeader(false).start();
         Socket socket = makeClientSocket("http")) {
      socket.setSoTimeout((int) Duration.ofSeconds(10).toMillis());

      var request = "POST / HTTP/1.1\r\nHost: localhost\r\nExpect: 200-ok\r\nContent-Length: 4\r\n\r\nbody";
      socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));

      assertHTTPResponseEquals(socket, "HTTP/1.1 417 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      assertFalse(handlerCalled.get(), "Handler should not run when Expect is unsupported");
    }
  }

  @Test
  public void expect_continue_on_http_10_ignored() throws Exception {
    // Use case: The continue expectation on an HTTP/1.0 request is ignored, so no interim response is sent and the
    // handler reads the body and answers normally.
    // Spec: RFC 9110 §10.1.1.
    var body = new AtomicReference<String>();
    HTTPHandler handler = (req, res) -> {
      body.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.US_ASCII));
      res.setStatus(200);
    };

    try (HTTPServer ignored = makeServer("http", handler).withSendDateHeader(false).start();
         Socket socket = makeClientSocket("http")) {
      socket.setSoTimeout((int) Duration.ofSeconds(10).toMillis());
      var request = "POST / HTTP/1.0\r\nHost: localhost\r\nExpect: 100-continue\r\nContent-Length: 4\r\n\r\nbody";
      socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertEquals(response, "HTTP/1.1 200 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      assertEquals(body.get(), "body");
    }
  }

  @Test
  public void expect_continue_mixed_case_accepted() throws Exception {
    // Use case: The continue expectation is matched case-insensitively, so the server sends the interim response, then
    // the handler reads the body and responds.
    var received = new AtomicReference<String>();
    HTTPHandler handler = (req, res) -> {
      received.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
      res.setStatus(200);
    };

    try (HTTPServer ignored = makeServer("http", handler).withSendDateHeader(false).start();
         Socket socket = makeClientSocket("http")) {
      socket.setSoTimeout((int) Duration.ofSeconds(10).toMillis());
      var in = socket.getInputStream();
      var out = socket.getOutputStream();

      // Send only the preamble and wait for the interim response.
      var preamble = "POST / HTTP/1.1\r\nHost: localhost\r\nExpect: 100-Continue\r\nContent-Length: 4\r\n"
          + "Connection: close\r\n\r\n";
      out.write(preamble.getBytes(StandardCharsets.US_ASCII));
      out.flush();
      assertEquals(readResponseHead(in), "HTTP/1.1 100 Continue\r\n\r\n");

      // Send the body and read the final response.
      out.write("body".getBytes(StandardCharsets.US_ASCII));
      out.flush();
      String response = new String(in.readAllBytes(), StandardCharsets.US_ASCII);
      assertEquals(response, "HTTP/1.1 200 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      assertEquals(received.get(), "body");
    }
  }

  @Test
  public void expect_on_http_10_with_unsupported_expectation_returns_417() throws Exception {
    // Use case: An unsupported expectation on an HTTP/1.0 request is rejected with 417 and the handler does not run,
    // the same as on HTTP/1.1.
    AtomicBoolean handlerCalled = new AtomicBoolean(false);
    HTTPHandler handler = (req, res) -> {
      handlerCalled.set(true);
      res.setStatus(200);
    };

    try (HTTPServer ignored = makeServer("http", handler).withSendDateHeader(false).start();
         Socket socket = makeClientSocket("http")) {
      socket.setSoTimeout((int) Duration.ofSeconds(10).toMillis());

      var request = "POST / HTTP/1.0\r\nHost: localhost\r\nExpect: 200-ok\r\nContent-Length: 4\r\n\r\nbody";
      socket.getOutputStream().write(request.getBytes(StandardCharsets.UTF_8));

      assertHTTPResponseEquals(socket, "HTTP/1.1 417 \r\nconnection: close\r\ncontent-length: 0\r\n\r\n");
      assertFalse(handlerCalled.get(), "Handler should not run when Expect is unsupported");
    }
  }

  @Test
  public void expect_validator_other_status_closes_connection() throws Exception {
    // Use case: When the validator answers with a final status other than continue, that status is written as the
    // response, the handler does not run, and the connection is closed without reading a body.
    AtomicBoolean handlerCalled = new AtomicBoolean(false);
    HTTPHandler handler = (req, res) -> {
      handlerCalled.set(true);
      res.setStatus(200);
    };
    ExpectValidator validator = (req, res) -> res.setStatus(401);

    try (HTTPServer ignored = makeServer("http", handler, null, validator).withSendDateHeader(false).start();
         Socket socket = makeClientSocket("http")) {
      socket.setSoTimeout((int) Duration.ofSeconds(10).toMillis());

      // Send only the preamble; the body is never sent.
      var request = "POST / HTTP/1.1\r\nHost: localhost\r\nExpect: 100-continue\r\nContent-Length: 4\r\n\r\n";
      socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));

      // The validator's status is the whole response and the server closes the connection.
      String response = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
      assertEquals(response, "HTTP/1.1 401 \r\n\r\n");
      assertFalse(handlerCalled.get(), "Handler should not run when the validator rejects the request");
    }
  }
}
