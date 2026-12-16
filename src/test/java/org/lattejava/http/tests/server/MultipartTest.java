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

import java.nio.file.Files;
import java.time.Duration;

import static org.testng.Assert.*;

/**
 * Tests the HTTP server with multipart/form-data requests.
 *
 * @author Brian Pontarelli
 */
public class MultipartTest extends BaseTest {
  public static final String Body = """
      ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
      Content-Disposition: form-data; name="foo"\r
      \r
      bar\r
      ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
      Content-Disposition: form-data; name="file"; filename="foo.jpg"\r
      Content-Type: text/plain; charset=ISO-8859-1\r
      \r
      filecontents\r
      ------WebKitFormBoundaryTWfMVJErBoLURJIe--""";

  public static final String ExpectedResponse = "{\"version\":\"42\"}";

  public static final String TwoFileBody = """
      ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
      Content-Disposition: form-data; name="first"; filename="first.txt"\r
      \r
      first\r
      ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
      Content-Disposition: form-data; name="second"; filename="second.txt"\r
      \r
      second\r
      ------WebKitFormBoundaryTWfMVJErBoLURJIe--""";

  @Test(dataProvider = "schemes")
  public void post(String scheme) throws Exception {
    // Use case: A multipart body with a parameter and a file reaches the handler parsed, and the server deletes the
    // temporary file once the request completes.
    var uploaded = new AtomicReference<Path>();
    HTTPHandler handler = (req, res) -> {
      assertEquals(req.getContentType(), "multipart/form-data");

      Map<String, List<String>> form = req.getFormData();
      assertEquals(form.get("foo"), List.of("bar"));

      List<FileInfo> files = req.getFiles();
      assertEquals(files.getFirst().contentType(), "text/plain");
      assertEquals(files.getFirst().encoding(), StandardCharsets.ISO_8859_1);
      assertEquals(files.getFirst().name(), "file");
      assertEquals(Files.readString(files.getFirst().file()), "filecontents");
      uploaded.set(files.getFirst().file());

      res.setHeader(HTTPValues.Headers.ContentType, "text/plain");
      res.setHeader("Content-Length", "16");
      res.setStatus(200);

      // Leave the stream open so the server sends the response only after its temporary file cleanup has run.
      res.getOutputStream().write(ExpectedResponse.getBytes());
    };

    CountingInstrumenter instrumenter = new CountingInstrumenter();
    try (HTTPServer ignore = makeServer(scheme, handler, instrumenter)
        .withMultipartConfiguration(new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow))
        .start();
         var client = makeClient(scheme, null)) {
      URI uri = makeURI(scheme, "");
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(uri)
                     .header(HTTPValues.Headers.ContentType, "multipart/form-data; boundary=----WebKitFormBoundaryTWfMVJErBoLURJIe")
                     .POST(HttpRequest.BodyPublishers.ofString(Body)).build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8)
      );

      assertEquals(response.statusCode(), 200);
      assertEquals(response.body(), ExpectedResponse);
      assertNotNull(uploaded.get());
      assertFalse(Files.exists(uploaded.get()), "Expected the server to delete [" + uploaded.get() + "]");
    }
  }

  @Test(dataProvider = "schemes")
  public void post_invalidMultipartBody(String scheme) throws Exception {
    // Use case: A multipart part without a Content-Disposition header is rejected with a 400.
    String body = """
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Type: text/plain\r
        \r
        bar\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""";

    var response = postMultipart(scheme, new MultipartConfiguration(), body, (req, res) -> {
      req.getFormData();
      res.setStatus(200);
    });
    assertEquals(response.statusCode(), 400);
  }

  @Test(dataProvider = "httpVersions")
  public void post_part_with_unknown_charset(HttpClient.Version version) throws Exception {
    // Use case: A part whose Content-Type names an unknown charset is a bad request, on both HTTP/1.1 and HTTP/2, and
    // the handler's own response is never sent.
    String body = """
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"\r
        Content-Type: text/plain; charset=bogus\r
        \r
        bar\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""";

    HTTPHandler handler = (req, res) -> {
      req.getFormData();
      res.setStatus(200);
    };

    try (HTTPServer ignore = makeServer("https", handler).start();
         var client = HttpClient.newBuilder().sslContext(SecurityTools.clientContext(rootCertificate)).version(version).build()) {
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI("https", ""))
                     .header(HTTPValues.Headers.ContentType, "multipart/form-data; boundary=----WebKitFormBoundaryTWfMVJErBoLURJIe")
                     .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
          HttpResponse.BodyHandlers.discarding()
      );
      assertEquals(response.version(), version);
      assertEquals(response.statusCode(), 400);
    }
  }

  @Test(dataProvider = "schemes")
  public void post_server_configuration_fileCount_atMaximum(String scheme) throws Exception {
    // Use case: A request with exactly the maximum number of files is accepted and the handler sees every file.
    withScheme(scheme)
        .withFileCount(3)
        .withConfiguration(config -> config.withMultipartConfiguration(
            new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow).withMaxFileCount(3)))
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-type: application/json\r
            content-length: 16\r
            \r
            {"version":"42"}""")
        .expectNoExceptionOnWrite();
  }

  @Test(dataProvider = "schemes")
  public void post_server_configuration_fileCount_unlimited(String scheme) throws Exception {
    // Use case: Disabling the file count limit accepts more files than the default maximum allows.
    int count = new MultipartConfiguration().getMaxFileCount() + 1;
    withScheme(scheme)
        .withFileCount(count)
        .withConfiguration(config -> config.withMultipartConfiguration(
            new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow).withMaxFileCount(-1)))
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-type: application/json\r
            content-length: 16\r
            \r
            {"version":"42"}""")
        .expectNoExceptionOnWrite();
  }

  @Test(dataProvider = "schemes")
  public void post_server_configuration_fileSize_atMaximum(String scheme) throws Exception {
    // Use case: A file exactly the maximum file size is accepted.
    withScheme(scheme)
        .withFileSize(1024)
        .withConfiguration(config -> config.withMultipartConfiguration(
            new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow).withMaxFileSize(1024)))
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-type: application/json\r
            content-length: 16\r
            \r
            {"version":"42"}""")
        .expectNoExceptionOnWrite();
  }

  @Test(dataProvider = "schemes")
  public void post_server_configuration_fileSize_overMaximum(String scheme) throws Exception {
    // Use case: A file one byte over the maximum file size is rejected with a 413 and the connection is closed.
    withScheme(scheme)
        .withFileSize(1024)
        .withConfiguration(config -> config.withMultipartConfiguration(
            new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow).withMaxFileSize(1023)))
        .expectResponse("""
            HTTP/1.1 413 \r
            connection: close\r
            content-length: 0\r
            \r
            """)
        .expectNoExceptionOnWrite();
  }

  @Test(dataProvider = "schemes")
  public void post_server_configuration_fileSize_overMaximum_ignorePolicy(String scheme) throws Exception {
    // Use case: The maximum file size is still enforced with a 413 when the upload policy ignores files.
    withScheme(scheme)
        .withFileSize(1024)
        .withConfiguration(config -> config.withMultipartConfiguration(
            new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Ignore).withMaxFileSize(1023)))
        .expectResponse("""
            HTTP/1.1 413 \r
            connection: close\r
            content-length: 0\r
            \r
            """)
        .expectNoExceptionOnWrite();
  }

  @Test(dataProvider = "schemes")
  public void post_temporaryFiles_keptWhenDeletionDisabled(String scheme) throws Exception {
    // Use case: With temporary file deletion turned off in the server configuration, uploaded files remain on disk
    // after the request completes.
    var configuration = new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
                                                    .withDeleteTemporaryFiles(false);
    assertUploadedFileKept(scheme, configuration, _ -> {
    });
  }

  @Test(dataProvider = "schemes")
  public void post_temporaryFiles_keptWhenRequestDisablesDeletion(String scheme) throws Exception {
    // Use case: A handler that turns off temporary file deletion for its own request keeps the uploaded files on disk
    // even though the server deletes them by default.
    var configuration = new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow);
    assertUploadedFileKept(scheme, configuration,
        req -> req.getMultiPartStreamProcessor().getMultiPartConfiguration().withDeleteTemporaryFiles(false));
  }

  @Test(dataProvider = "schemes")
  public void post_temporaryFiles_notDeletedByHandler_areDeletedByServer(String scheme) throws Exception {
    // Use case: With the default configuration, the server deletes every uploaded temporary file after the handler
    // returns, without the handler removing them.
    List<Path> uploaded = new CopyOnWriteArrayList<>();
    HTTPHandler handler = (req, res) -> {
      for (FileInfo file : req.getFiles()) {
        assertTrue(Files.exists(file.file()));
        uploaded.add(file.file());
      }
      res.setStatus(200);
    };

    var configuration = new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow);
    var response = postMultipart(scheme, configuration, TwoFileBody, handler);
    assertEquals(response.statusCode(), 200);

    // The handler saw both files and the server removed them before responding.
    assertEquals(uploaded.size(), 2);
    for (Path file : uploaded) {
      assertFalse(Files.exists(file), "Expected the server to delete [" + file + "]");
    }
  }

  @DataProvider
  public Object[][] httpVersions() {
    return new Object[][]{
        {HttpClient.Version.HTTP_1_1},
        {HttpClient.Version.HTTP_2}
    };
  }

  @Test(dataProvider = "httpVersions")
  public void post_file_name_with_percent_sign(HttpClient.Version version) throws Exception {
    // Use case: An uploaded file whose name holds a percent sign reaches the handler under the name the client sent,
    // on both HTTP/1.1 and HTTP/2. Browsers send a percent sign in a file name as it is.
    String body = """
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="first"; filename="100% done.pdf"\r
        \r
        first\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="second"; filename="C++ notes %41.txt"\r
        \r
        second\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""";

    var fileNames = new AtomicReference<List<String>>();
    HTTPHandler handler = (req, res) -> {
      fileNames.set(req.getFiles().stream().map(FileInfo::fileName).toList());
      res.setStatus(200);
    };

    try (HTTPServer ignore = makeServer("https", handler)
        .withMultipartConfiguration(new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow))
        .start();
         var client = HttpClient.newBuilder().sslContext(SecurityTools.clientContext(rootCertificate)).version(version).build()) {
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI("https", ""))
                     .header(HTTPValues.Headers.ContentType, "multipart/form-data; boundary=----WebKitFormBoundaryTWfMVJErBoLURJIe")
                     .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
          HttpResponse.BodyHandlers.discarding()
      );
      assertEquals(response.version(), version);
      assertEquals(response.statusCode(), 200);
      assertEquals(fileNames.get(), List.of("100% done.pdf", "C++ notes %41.txt"));
    }
  }

  @Test(dataProvider = "httpVersions")
  public void post_temporary_files_deleted_after_request(HttpClient.Version version) throws Exception {
    // Use case: The temporary file for an uploaded multipart file is deleted once the request completes, on both
    // HTTP/1.1 and HTTP/2.
    var uploaded = new AtomicReference<Path>();
    HTTPHandler handler = (req, res) -> {
      uploaded.set(req.getFiles().getFirst().file());
      res.setStatus(200);
    };

    try (HTTPServer ignore = makeServer("https", handler)
        .withMultipartConfiguration(new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow))
        .start();
         var client = HttpClient.newBuilder().sslContext(SecurityTools.clientContext(rootCertificate)).version(version).build()) {
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI("https", ""))
                     .header(HTTPValues.Headers.ContentType, "multipart/form-data; boundary=----WebKitFormBoundaryTWfMVJErBoLURJIe")
                     .POST(HttpRequest.BodyPublishers.ofString(Body)).build(),
          HttpResponse.BodyHandlers.discarding()
      );
      assertEquals(response.version(), version);
      assertEquals(response.statusCode(), 200);
      assertNotNull(uploaded.get());

      // HTTP/2 deletes after the response is sent, so allow the handler thread a moment to finish.
      long deadline = System.currentTimeMillis() + 2000;
      while (Files.exists(uploaded.get()) && System.currentTimeMillis() < deadline) {
        Thread.sleep(25);
      }
      boolean exists = Files.exists(uploaded.get());
      Files.deleteIfExists(uploaded.get());
      assertFalse(exists, "The temporary file [" + uploaded.get() + "] was not deleted");
    }
  }

  @DataProvider
  public Object[][] malformedBodies() {
    List<String> bodies = List.of(
        // A part without a Content-Disposition header.
        """
            ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
            Content-Type: text/plain\r
            \r
            bar\r
            ------WebKitFormBoundaryTWfMVJErBoLURJIe--""",
        // A part whose Content-Disposition header has no name.
        """
            ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
            Content-Disposition: form-data\r
            \r
            bar\r
            ------WebKitFormBoundaryTWfMVJErBoLURJIe--""",
        // A body that ends in the middle of a part.
        """
            ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
            Content-Disposition: form-data; name="foo"\r
            \r
            bar""",
        // A boundary followed by something other than a line ending or the closing dashes.
        """
            ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
            Content-Disposition: form-data; name="foo"\r
            \r
            bar\r
            ------WebKitFormBoundaryTWfMVJErBoLURJIe;;""",
        // A body without any boundary.
        "This body is long enough to hold a boundary, and it doesn't contain one."
    );

    List<Object[]> cases = new ArrayList<>();
    for (HttpClient.Version version : List.of(HttpClient.Version.HTTP_1_1, HttpClient.Version.HTTP_2)) {
      for (String body : bodies) {
        cases.add(new Object[]{version, body});
      }
    }
    return cases.toArray(Object[][]::new);
  }

  @Test(dataProvider = "malformedBodies")
  public void post_malformed_body_is_a_client_error(HttpClient.Version version, String body) throws Exception {
    // Use case: A multipart body that can't be parsed is the client's mistake. HTTP/1.1 and HTTP/2 answer it with the
    // same client error, and neither reports it as a failure of the handler.
    var reported = new AtomicInteger();
    HTTPHandler handler = (req, res) -> {
      req.getFormData();
      res.setStatus(200);
    };

    try (HTTPServer ignore = makeServer("https", handler).withUnexpectedExceptionHandler(_ -> reported.incrementAndGet()).start();
         var client = HttpClient.newBuilder().sslContext(SecurityTools.clientContext(rootCertificate)).version(version).build()) {
      var response = client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI("https", ""))
                     .header(HTTPValues.Headers.ContentType, "multipart/form-data; boundary=----WebKitFormBoundaryTWfMVJErBoLURJIe")
                     .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
          HttpResponse.BodyHandlers.discarding()
      );
      assertEquals(response.version(), version);
      assertEquals(response.statusCode(), 400);
      assertEquals(reported.get(), 0, "The unexpected exception handler was called for a client error");
    }
  }

  @Test(dataProvider = "schemes")
  public void post_server_configuration_fileTooBig(String scheme) throws Exception {
    // File too big even though the overall request size is ok.
    withScheme(scheme)
        .withFileSize(10 * 1024 * 1024) // 10 Mb
        .withConfiguration(config -> config.withMultipartConfiguration(
            new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
                                        // Max file size is 2Mb
                                        .withMaxFileSize(2 * 1024 * 1024))
        )
        .expectResponse("""
            HTTP/1.1 413 \r
            connection: close\r
            content-length: 0\r
            \r
            """)
        .assertOptionalExceptionOnWrite(SocketException.class);
  }

  @Test(dataProvider = "schemes")
  public void post_server_configuration_file_upload_allow(String scheme) throws Exception {
    // File uploads allowed
    withScheme(scheme)
        .withFileCount(5)
        .withConfiguration(config -> config.withMultipartConfiguration(
            new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow))
        )
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-type: application/json\r
            content-length: 16\r
            \r
            {"version":"42"}""")
        .expectNoExceptionOnWrite();
  }

  @Test(dataProvider = "schemes")
  public void post_server_configuration_file_upload_ignore(String scheme) throws Exception {
    // File uploads ignored
    withScheme(scheme)
        .withFileCount(5)
        .withConfiguration(config -> config.withMultipartConfiguration(
            new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Ignore))
        )
        // Ignored means that we will not see any files in the request handler
        .expectedFileCount(0)
        .expectResponse("""
            HTTP/1.1 200 \r
            connection: keep-alive\r
            content-type: application/json\r
            content-length: 16\r
            \r
            {"version":"42"}""")
        .expectNoExceptionOnWrite();
  }

  @Test(dataProvider = "schemes")
  public void post_server_configuration_file_upload_reject(String scheme) throws Exception {
    // File uploads rejected
    withScheme(scheme)
        .withConfiguration(config -> config.withMultipartConfiguration(
            new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Reject))
        )
        // 5 * 1 MB = 5 Megabytes
        .withFileCount(5)
        .withFileSize(1024 * 1024)
        .expectResponse("""
            HTTP/1.1 422 \r
            connection: close\r
            content-length: 0\r
            \r
            """)
        // If the request is large enough, because we throw an exception before we have emptied the InputStream
        // we will take an exception while trying to write all the bytes to the server.
        .assertOptionalExceptionOnWrite(SocketException.class);

  }

  @Test(dataProvider = "schemes")
  public void post_boundaryLength(String scheme) throws Exception {
    // Use case: A boundary as long as the multipart buffer can hold is parsed, and one character longer is rejected with
    // 400 instead of a server error.
    var received = new AtomicReference<Map<String, List<String>>>();
    HTTPHandler handler = (req, res) -> {
      received.set(req.getFormData());
      res.setStatus(200);
    };

    int maxBoundaryLength = new MultipartConfiguration().getMultipartBufferSize() / 2;
    try (var client = makeClient(scheme, null); var ignore = makeServer(scheme, handler).start()) {
      // The longest boundary the buffer can hold works.
      assertEquals(postMultipart(client, scheme, "X".repeat(maxBoundaryLength)), 200);
      assertEquals(received.get(), Map.of("foo", List.of("bar")));

      // One character more is a bad request and the handler's form data is never produced.
      received.set(null);
      assertEquals(postMultipart(client, scheme, "X".repeat(maxBoundaryLength + 1)), 400);
      assertNull(received.get());
    }
  }

  private int postMultipart(HttpClient client, String scheme, String boundary) throws Exception {
    String body = "--" + boundary + "\r\nContent-Disposition: form-data; name=\"foo\"\r\n\r\nbar\r\n--" + boundary + "--";
    return client.send(
        HttpRequest.newBuilder()
                   .uri(makeURI(scheme, ""))
                   .header(HTTPValues.Headers.ContentType, "multipart/form-data; boundary=" + boundary)
                   .POST(HttpRequest.BodyPublishers.ofString(body))
                   .build(),
        HttpResponse.BodyHandlers.discarding()).statusCode();
  }

  @Test(dataProvider = "schemes")
  public void post_server_configuration_requestTooBig(String scheme) throws Exception {
    // Request too big, file size is ok, overall request size too big.
    withScheme(scheme)
        .withFileSize(1024 * 1024)   // 1 Mb
        .withFileCount(15)           // 15 files
        .withConfiguration(config -> config.withMultipartConfiguration(
                                               new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
                                                                           .withMaxFileSize(2 * 1024 * 1024))
                                           .withMaxRequestBodySize(Map.of("*", 3L * 1024 * 1024))
        )
        .expectResponse("""
            HTTP/1.1 413 \r
            connection: close\r
            content-length: 0\r
            \r
            """)
        // If the request is large enough, because we throw an exception before we have emptied the InputStream
        // we will take an exception while trying to write all the bytes to the server.
        .assertOptionalExceptionOnWrite(SocketException.class);
  }

  @Test(dataProvider = "schemes")
  public void post_server_configuration_requestTooBig_maxBodySize(String scheme) throws Exception {
    // Request too big, file size is ok, overall request size too big.
    // - Total body size is bounded by maxRequestBodySize; 15 files × 1 MB = 15 MB exceeds the 3 MB cap.
    withScheme(scheme)
        .withFileSize(1024 * 1024)   // 1 Megabyte
        .withFileCount(15)           // 15 files
        .withConfiguration(config -> config.withMultipartConfiguration(
                                               new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow))
                                           // Max request size is 3 Megabytes
                                           .withMaxRequestBodySize(Map.of("*", 3L * 1024 * 1024))
        )
        .expectResponse("""
            HTTP/1.1 413 \r
            connection: close\r
            content-length: 0\r
            \r
            """)
        // If the request is large enough, because we throw an exception before we have emptied the InputStream
        // we will take an exception while trying to write all the bytes to the server.
        .assertOptionalExceptionOnWrite(SocketException.class);
  }

  private void assertUploadedFileKept(String scheme, MultipartConfiguration configuration,
                                      Consumer<HTTPRequest> beforeParse) throws Exception {
    var uploaded = new AtomicReference<Path>();
    HTTPHandler handler = (req, res) -> {
      beforeParse.accept(req);
      uploaded.set(req.getFiles().getFirst().file());
      res.setStatus(200);
    };

    try {
      var response = postMultipart(scheme, configuration, Body, handler);
      assertEquals(response.statusCode(), 200);

      // The response is sent after the cleanup step, so the file is still present only if cleanup skipped it.
      assertNotNull(uploaded.get());
      assertEquals(Files.readString(uploaded.get()), "filecontents");
    } finally {
      if (uploaded.get() != null) {
        Files.deleteIfExists(uploaded.get());
      }
    }
  }

  private HttpResponse<String> postMultipart(String scheme, MultipartConfiguration configuration, String body,
                                             HTTPHandler handler) throws Exception {
    try (var client = makeClient(scheme, null);
         var ignore = makeServer(scheme, handler).withMultipartConfiguration(configuration).start()) {
      return client.send(
          HttpRequest.newBuilder()
                     .uri(makeURI(scheme, ""))
                     .header(HTTPValues.Headers.ContentType,
                         "multipart/form-data; boundary=----WebKitFormBoundaryTWfMVJErBoLURJIe")
                     .POST(HttpRequest.BodyPublishers.ofString(body))
                     .build(),
          _ -> HttpResponse.BodySubscribers.ofString(StandardCharsets.UTF_8));
    }
  }

  private Builder withScheme(String scheme) {
    return new Builder(scheme);
  }

  @SuppressWarnings({"StringConcatenationInLoop", "unused", "UnusedReturnValue"})
  private class Builder {
    private Consumer<HTTPServerConfiguration> configuration;

    private int expectedFileCount = 1;

    private int fileCount = 1;

    private int fileSize = 42;

    private String scheme;

    private Exception thrownOnWrite;

    private final List<Path> uploadedFiles = new CopyOnWriteArrayList<>();

    public Builder(String scheme) {
      this.scheme = scheme;
    }

    public Builder assertOptionalExceptionOnWrite(Class<? extends Exception> clazz) {
      // Note that this assertion really depends upon the system the test is run on, the size of the request, and the amount of data that can be cached.
      // - So this is an optional assertion - if exception is not null, then we should be able to assert some attributes.
      // - With the larger sizes this exception is mostly always thrown when running tests locally, but in GHA, it doesn't always occur.
      if (thrownOnWrite != null) {
        assertEquals(thrownOnWrite.getClass(), clazz);
      }

      return this;
    }

    public Builder expectNoExceptionOnWrite() {
      assertNull(thrownOnWrite);
      return this;
    }

    @SuppressWarnings("resource")
    public Builder expectResponse(String response) throws Exception {
      HTTPHandler handler = (req, res) -> {
        assertEquals(req.getContentType(), "multipart/form-data");

        Map<String, List<String>> form = req.getFormData();
        assertEquals(form.get("foo"), List.of("bar"));

        List<FileInfo> files = req.getFiles();
        assertEquals(files.size(), expectedFileCount);
        for (FileInfo file : files) {
          assertEquals(file.contentType(), "text/plain");
          assertEquals(file.encoding(), StandardCharsets.ISO_8859_1);
          assertEquals(file.name(), "file");
          assertEquals(Files.readString(file.file()), "X".repeat(fileSize));
          uploadedFiles.add(file.file());
        }

        res.setHeader(HTTPValues.Headers.ContentType, "application/json");
        res.setHeader("Content-Length", "16");
        res.setStatus(200);

        // Leave the stream open so the server sends the response only after its temporary file cleanup has run.
        res.getOutputStream().write(ExpectedResponse.getBytes());
      };

      HTTPServer server = makeServer(scheme, handler, (Instrumenter) null)
          .withInitialReadTimeout(Duration.ofSeconds(30))
          .withKeepAliveTimeoutDuration(Duration.ofSeconds(30))
          .withMinimumWriteThroughput(1024)
          .withMinimumReadThroughput(1024)
          // Suppress auto-Date so the byte-exact response assertions in this test stay deterministic — these tests verify
          // multipart parsing and upload policy enforcement, not the Date header.
          .withSendDateHeader(false);

      if (configuration != null) {
        configuration.accept(server.configuration());
      }

      // Server level configuration : File uploads are disabled
      try (HTTPServer ignore = server.start();
           Socket socket = makeClientSocket(scheme)) {

        socket.setSoTimeout((int) Duration.ofSeconds(30).toMillis());

        // Build the request body per the builder specs.
        String boundary = "-----WebKitFormBoundaryTWfMVJErBoLURJIe";
        String body = boundary +
            """
                \r
                Content-Disposition: form-data; name="foo"\r
                \r
                bar\r
                """;

        String file = "X".repeat(fileSize);
        // Append files to the request body
        for (int i = 0; i < fileCount; i++) {
          body += boundary;
          body += """
              \r
              Content-Disposition: form-data; name="file"; filename="foo.jpg"\r
              Content-Type: text/plain; charset=ISO-8859-1\r
              \r
              {file}\r
              """.replace("{file}", file);
        }

        body += boundary + "--";

        int contentLength = body.getBytes(StandardCharsets.UTF_8).length;
        String request = """
            POST / HTTP/1.1\r
            Host: cyberdyne-systems.com\r
            Content-Length: {contentLength}\r
            Content-Type: multipart/form-data; boundary=---WebKitFormBoundaryTWfMVJErBoLURJIe\r
            \r
            {body}""".replace("{body}", body)
                     .replace("{contentLength}", contentLength + "");

        var os = socket.getOutputStream();
        // Do our best to write, but catch exceptions, and continue, and we can optionally asert on them.
        try {
          os.write(request.getBytes(StandardCharsets.UTF_8));
        } catch (Exception e) {
          thrownOnWrite = e;
        }

        assertHTTPResponseEquals(socket, response);
      }

      // The server deletes every temporary file the handler saw.
      for (Path file : uploadedFiles) {
        assertFalse(Files.exists(file), "Expected the server to delete [" + file + "]");
      }

      return this;
    }

    public Builder expectedFileCount(int expectedFileCount) {
      this.expectedFileCount = expectedFileCount;
      return this;
    }

    public Builder withConfiguration(Consumer<HTTPServerConfiguration> configuration) {
      this.configuration = configuration;
      return this;
    }

    public Builder withFileCount(int fileCount) {
      this.fileCount = fileCount;
      this.expectedFileCount = fileCount;
      return this;
    }

    public Builder withFileSize(int fileSize) {
      this.fileSize = fileSize;
      return this;
    }

    public void withScheme(String scheme) {
      this.scheme = scheme;
    }
  }
}
