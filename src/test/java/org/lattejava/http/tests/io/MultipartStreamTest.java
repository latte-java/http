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
package org.lattejava.http.tests.io;

import module java.base;
import module org.lattejava.http;
import module org.testng;
import java.nio.file.Files;

import org.lattejava.http.ParseException;

import static org.testng.Assert.*;

/**
 * @author Brian Pontarelli
 */
public class MultipartStreamTest {
  private MultipartFileManager fileManager;

  @AfterMethod
  public void afterMethod() {
    for (var file : fileManager.getTemporaryFiles()) {
      try {
        Files.deleteIfExists(file);
      } catch (Exception e) {
        throw new RuntimeException(e);
      }
    }
  }

  @DataProvider(name = "badBoundary")
  public Object[][] badBoundary() {
    return new Object[][]{
        {"""
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"\r
        \r
        bar----WebKitFormBoundaryTWfMVJErBoLURJIe--"""},
        {"""
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"\r
        \r
        bar------WebKitFormBoundaryTWfMVJErBoLURJIe--"""}
    };
  }

  @Test(dataProvider = "badBoundary", expectedExceptions = ParseException.class, expectedExceptionsMessageRegExp = "Invalid multipart body. Ran out of data while processing.")
  public void bad_boundaryParameter(String boundary) throws IOException {
    new MultipartStream(new ByteArrayInputStream(boundary.getBytes()), "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes(), fileManager, new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow))
        .process(new HashMap<>(), new LinkedList<>());
  }

  @BeforeMethod
  public void beforeMethod() {
    var multipartConfiguration = new MultipartConfiguration();
    Path tempDir = Paths.get(multipartConfiguration.getTemporaryFileLocation());
    fileManager = new DefaultMultipartFileManager(tempDir, multipartConfiguration.getTemporaryFilenamePrefix(), multipartConfiguration.getTemporaryFilenameSuffix());
  }

  @Test
  public void bufferSizeAtTwiceTheBoundaryLengthIsAccepted() throws IOException {
    // Use case: A multipart buffer exactly twice the boundary length is the smallest accepted and still parses a body.
    byte[] boundary = "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes();
    var configuration = new MultipartConfiguration().withMultipartBufferSize(boundary.length * 2);
    var stream = new MultipartStream(new ByteArrayInputStream("""
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"\r
        \r
        bar\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""".getBytes()), boundary, fileManager, configuration);

    Map<String, List<String>> parameters = new HashMap<>();
    stream.process(parameters, new LinkedList<>());
    assertEquals(parameters.get("foo"), List.of("bar"));
  }

  @Test
  public void bufferSizeSmallerThanTwiceTheBoundaryLengthIsRejected() {
    // Use case: A multipart buffer one byte smaller than twice the boundary length is rejected when the stream is
    // built.
    byte[] boundary = "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes();
    var configuration = new MultipartConfiguration().withMultipartBufferSize(boundary.length * 2 - 1);

    var e = expectThrows(IllegalArgumentException.class,
        () -> new MultipartStream(new ByteArrayInputStream(new byte[0]), boundary, fileManager, configuration));
    assertEquals(e.getMessage(),
        "The buffer size specified for the MultipartStream is too small. Must be double the boundary length.");
  }

  @Test
  public void emptyBody() {
    // Use case: An empty multipart body is rejected as a parse error before any part is read.
    assertProcessFails("", new MultipartConfiguration(), "Invalid multipart body. The body is empty.");
  }

  @Test
  public void fileCountAtMaximumIsAccepted() throws IOException {
    // Use case: A body with exactly the maximum number of files is accepted and every file is returned.
    List<FileInfo> files = new ArrayList<>();
    var configuration = new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
                                                    .withMaxFileCount(3);
    process(filesBody(3), configuration, new HashMap<>(), files);
    assertEquals(files.size(), 3);
  }

  @Test
  public void fileCountUnlimited() throws IOException {
    // Use case: Disabling the file count limit accepts more files than the default maximum allows.
    var configuration = new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow);
    int count = configuration.getMaxFileCount() + 1;

    List<FileInfo> files = new ArrayList<>();
    process(filesBody(count), configuration.withMaxFileCount(-1), new HashMap<>(), files);
    assertEquals(files.size(), count);
  }

  @Test
  public void fileSizeAtMaximumIsAccepted() throws IOException {
    // Use case: A file exactly the maximum file size is accepted and written to disk intact.
    String contents = "X".repeat(1024);
    List<FileInfo> files = new ArrayList<>();
    var configuration = new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
                                                    .withMaxFileSize(1024);
    process(fileBody(contents), configuration, new HashMap<>(), files);

    assertEquals(files.size(), 1);
    assertEquals(Files.readString(files.getFirst().file()), contents);
  }

  @Test
  public void fileSizeOverMaximumIsRejected() {
    // Use case: A file one byte over the maximum file size is rejected with a content too large error.
    var configuration = new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
                                                    .withMaxFileSize(1023);
    var e = expectThrows(ContentTooLargeException.class,
        () -> process(fileBody("X".repeat(1024)), configuration, new HashMap<>(), new ArrayList<>()));
    assertEquals(e.getMessage(), "The maximum size of a single file in a multipart stream has been exceeded. The maximum file size is [1023] bytes.");
  }

  @Test
  public void fileSizeOverMaximumIsRejectedWhenUploadsAreIgnored() {
    // Use case: The maximum file size still applies when the upload policy ignores files instead of storing them.
    var configuration = new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Ignore)
                                                    .withMaxFileSize(1023);
    var e = expectThrows(ContentTooLargeException.class,
        () -> process(fileBody("X".repeat(1024)), configuration, new HashMap<>(), new ArrayList<>()));
    assertEquals(e.getMessage(), "The maximum size of a single file in a multipart stream has been exceeded. The maximum file size is [1023] bytes.");
    assertEquals(fileManager.getTemporaryFiles(), List.of());
  }

  @Test
  public void invalidBytesAfterBoundary() {
    // Use case: A boundary followed by anything other than CRLF or a closing double dash is rejected as a parse error.
    assertProcessFails("""
            ------WebKitFormBoundaryTWfMVJErBoLURJIeXX\r
            Content-Disposition: form-data; name="foo"\r
            \r
            bar\r
            ------WebKitFormBoundaryTWfMVJErBoLURJIe--""",
        new MultipartConfiguration(), "Unexpected characters [XX] follow a boundary.");
  }

  @Test
  public void missingContentDisposition() {
    // Use case: A part without a Content-Disposition header is rejected as a parse error.
    assertProcessFails("""
            ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
            Content-Type: text/plain\r
            \r
            bar\r
            ------WebKitFormBoundaryTWfMVJErBoLURJIe--""",
        new MultipartConfiguration(), "Invalid multipart body. A part is missing a [Content-Disposition] header.");
  }

  @Test
  public void missingName() {
    // Use case: A part whose Content-Disposition has no name parameter is rejected as a parse error.
    assertProcessFails("""
            ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
            Content-Disposition: form-data; filename="foo.jpg"\r
            \r
            bar\r
            ------WebKitFormBoundaryTWfMVJErBoLURJIe--""",
        new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow),
        "Invalid multipart body. A part is missing a name parameter in the [Content-Disposition] header.");
  }

  @DataProvider
  public Object[][] partCharsetsThatCannotBeDecoded() {
    return new Object[][]{
        // Unknown charset.
        {"bogus"},
        // Illegal charset name.
        {"bad/name"},
    };
  }

  @Test(dataProvider = "partCharsetsThatCannotBeDecoded")
  public void partWithCharsetThatCannotBeDecoded(String charset) {
    // Use case: A part whose Content-Type names a charset that is unknown or not a legal name is rejected as a bad
    // request, as the same mistake on the request's own Content-Type is.
    String body = """
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"\r
        Content-Type: text/plain; charset={charset}\r
        \r
        bar\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""".replace("{charset}", charset);

    var e = expectThrows(BadRequestException.class,
        () -> process(body, new MultipartConfiguration(), new HashMap<>(), new ArrayList<>()));
    assertEquals(e.getMessage(), "A multipart part's Content-Type header has an unknown or illegal charset [" + charset + "]");
    assertEquals(e.getStatus(), 400);
  }

  @Test
  public void noBoundary() {
    // Use case: A non-empty body that never contains the boundary is rejected as a parse error.
    assertProcessFails("This body is long enough to search but it never contains the multipart boundary at all.",
        new MultipartConfiguration(), "Invalid multipart body. The body doesn't contain any boundaries.");
  }

  @Test
  public void boundaryInParameter() throws IOException {
    ByteArrayInputStream is = new ByteArrayInputStream("""
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"\r
        \r
        bar------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""".getBytes());
    Map<String, List<String>> parameters = new HashMap<>();
    List<FileInfo> files = new LinkedList<>();
    MultipartStream stream = new MultipartStream(is, "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes(), fileManager, new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow));
    stream.process(parameters, files);

    assertEquals(parameters.get("foo"), List.of("bar------WebKitFormBoundaryTWfMVJErBoLURJIe"));
  }

  @Test
  public void file() throws IOException {
    ByteArrayInputStream is = new ByteArrayInputStream("""
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"; filename="foo.jpg"\r
        \r
        filecontents\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""".getBytes());
    Map<String, List<String>> parameters = new HashMap<>();
    List<FileInfo> files = new LinkedList<>();
    MultipartStream stream = new MultipartStream(is, "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes(), fileManager, new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow));
    stream.process(parameters, files);

    assertEquals(files.size(), 1);
    assertEquals(files.getFirst().contentType(), "application/octet-stream");
    assertEquals(Files.readString(files.getFirst().file()), "filecontents");
    assertEquals(files.getFirst().fileName(), "foo.jpg");
    assertEquals(files.getFirst().name(), "foo");

    Files.delete(files.getFirst().file());
  }

  @Test
  public void mixed() throws IOException {
    ByteArrayInputStream is = new ByteArrayInputStream("""
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"\r
        \r
        bar\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="file"; filename="foo.jpg"\r
        \r
        filecontents\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""".getBytes());
    Map<String, List<String>> parameters = new HashMap<>();
    List<FileInfo> files = new LinkedList<>();
    MultipartStream stream = new MultipartStream(is, "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes(), fileManager, new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow));
    stream.process(parameters, files);

    assertEquals(parameters.get("foo"), List.of("bar"));

    assertEquals(files.size(), 1);
    assertEquals(files.getFirst().contentType(), "application/octet-stream");
    assertEquals(Files.readString(files.getFirst().file()), "filecontents");
    assertEquals(files.getFirst().fileName(), "foo.jpg");
    assertEquals(files.getFirst().name(), "file");

    Files.delete(files.getFirst().file());
  }

  @Test
  public void parameter() throws IOException {
    ByteArrayInputStream is = new ByteArrayInputStream("""
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"\r
        \r
        bar\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""".getBytes());
    Map<String, List<String>> parameters = new HashMap<>();
    List<FileInfo> files = new LinkedList<>();
    MultipartStream stream = new MultipartStream(is, "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes(), fileManager, new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow));
    stream.process(parameters, files);

    assertEquals(parameters.get("foo"), List.of("bar"));
  }

  @Test
  public void partialBoundaryInParameter() throws IOException {
    ByteArrayInputStream is = new ByteArrayInputStream("""
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"\r
        \r
        ------WebKitFormBoundaryTWfMVJErBoLURJI\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""".getBytes());
    Map<String, List<String>> parameters = new HashMap<>();
    List<FileInfo> files = new LinkedList<>();
    MultipartStream stream = new MultipartStream(is, "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes(), fileManager, new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow));
    stream.process(parameters, files);

    assertEquals(parameters.get("foo"), List.of("------WebKitFormBoundaryTWfMVJErBoLURJI"));
  }

  @DataProvider(name = "parts")
  public Object[][] parts() {
    String body = """
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"\r
        \r
        bar\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="file"; filename="foo.jpg"\r
        \r
        filecontents\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""";
    Object[][] invocations = new Object[body.length() - 1][];
    for (int i = 1; i < body.length(); i++) {
      invocations[i - 1] = new Object[]{i, new Parts(new byte[][]{body.substring(0, i).getBytes(), body.substring(i).getBytes()})};
    }
    return invocations;
  }

  @Test(dataProvider = "parts")
  public void separateParts(@SuppressWarnings("unused") int index, Parts parts) throws IOException {
    PartInputStream is = new PartInputStream(parts.parts);
    Map<String, List<String>> parameters = new HashMap<>();
    List<FileInfo> files = new LinkedList<>();
    MultipartStream stream = new MultipartStream(is, "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes(), fileManager, new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow));
    stream.process(parameters, files);

    assertEquals(parameters.get("foo"), List.of("bar"));

    assertEquals(files.size(), 1);
    assertEquals(files.getFirst().contentType(), "application/octet-stream");
    assertEquals(Files.readString(files.getFirst().file()), "filecontents");
    assertEquals(files.getFirst().fileName(), "foo.jpg");
    assertEquals(files.getFirst().name(), "file");

    Files.delete(files.getFirst().file());
  }

  /**
   * Regression for docs/design/2026-04-20-audit.md Vuln 5. The previous {@code start += end} arithmetic in
   * {@code MultipartStream.reload} overshot the real write offset whenever {@code InputStream.read} returned fewer
   * bytes than requested — a routine condition under TCP segmentation or slow/TLS clients. The loop then wrote
   * subsequent chunks into the wrong buffer positions, leaving uninitialized gaps that {@code findBoundary} would scan
   * as if they were real bytes, and eventually overrunning the buffer end with an {@code IndexOutOfBoundsException}.
   * This test drips the body one byte at a time, which forces {@code reload} to iterate enough times for the bug to
   * manifest; with the {@code start += read} fix it parses normally.
   */
  @Test
  public void trickling_one_byte_at_a_time() throws IOException {
    byte[] body = """
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="foo"\r
        \r
        bar\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="file"; filename="foo.jpg"\r
        \r
        filecontents\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""".getBytes();
    Map<String, List<String>> parameters = new HashMap<>();
    List<FileInfo> files = new LinkedList<>();
    MultipartStream stream = new MultipartStream(new TricklingInputStream(body), "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes(), fileManager, new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow));
    stream.process(parameters, files);

    assertEquals(parameters.get("foo"), List.of("bar"));
    assertEquals(files.size(), 1);
    assertEquals(Files.readString(files.getFirst().file()), "filecontents");
    assertEquals(files.getFirst().fileName(), "foo.jpg");
    assertEquals(files.getFirst().name(), "file");
    Files.delete(files.getFirst().file());
  }

  @Test
  public void parse_throws_when_maxFileCount_exceeded() throws IOException {
    String boundary = "----WebKitFormBoundaryTWfMVJErBoLURJIe";
    StringBuilder body = new StringBuilder();
    for (int i = 0; i < 3; i++) {
      body.append("--").append(boundary).append("\r\n")
          .append("content-disposition: form-data; name=\"file\"; filename=\"f").append(i).append(".txt\"\r\n")
          .append("content-type: text/plain\r\n\r\n")
          .append("hello").append("\r\n");
    }
    body.append("--").append(boundary).append("--\r\n");

    MultipartStream stream = new MultipartStream(
        new ByteArrayInputStream(body.toString().getBytes()),
        boundary.getBytes(),
        fileManager,
        new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow).withMaxFileCount(2));

    assertThrows(ContentTooLargeException.class, () -> stream.process(new HashMap<>(), new ArrayList<>()));
  }

  @Test
  public void truncated() throws IOException {
    ByteArrayInputStream is = new ByteArrayInputStream("""
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        """.getBytes());
    Map<String, List<String>> parameters = new HashMap<>();
    List<FileInfo> files = new LinkedList<>();
    MultipartStream stream = new MultipartStream(is, "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes(), fileManager, new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow));
    try {
      stream.process(parameters, files);
      fail("Expected to fail with a ParseException");

    } catch (ParseException e) {
      assertEquals(e.getMessage(), "Invalid multipart body. Ran out of data while processing.");
    }
  }

  private void assertProcessFails(String body, MultipartConfiguration configuration, String expectedMessage) {
    var e = expectThrows(ParseException.class, () -> process(body, configuration, new HashMap<>(), new ArrayList<>()));
    assertEquals(e.getMessage(), expectedMessage);
  }

  private String fileBody(String contents) {
    return """
        ------WebKitFormBoundaryTWfMVJErBoLURJIe\r
        Content-Disposition: form-data; name="file"; filename="foo.jpg"\r
        \r
        {contents}\r
        ------WebKitFormBoundaryTWfMVJErBoLURJIe--""".replace("{contents}", contents);
  }

  private String filesBody(int count) {
    StringBuilder body = new StringBuilder();
    for (int i = 0; i < count; i++) {
      body.append("------WebKitFormBoundaryTWfMVJErBoLURJIe\r\n")
          .append("Content-Disposition: form-data; name=\"file\"; filename=\"f").append(i).append(".txt\"\r\n")
          .append("\r\n")
          .append("hello\r\n");
    }
    body.append("------WebKitFormBoundaryTWfMVJErBoLURJIe--");
    return body.toString();
  }

  private void process(String body, MultipartConfiguration configuration, Map<String, List<String>> parameters,
                       List<FileInfo> files) throws IOException {
    new MultipartStream(new ByteArrayInputStream(body.getBytes(StandardCharsets.UTF_8)),
        "----WebKitFormBoundaryTWfMVJErBoLURJIe".getBytes(), fileManager, configuration)
        .process(parameters, files);
  }

  public static class PartInputStream extends InputStream {
    private final byte[][] parts;

    private int index;

    private int partIndex;

    public PartInputStream(byte[]... parts) {
      this.parts = parts;
    }

    public int read(byte[] buffer, int start, int count) {
      if (index > parts.length) {
        return -1;
      }

      int copied = Math.min(count, parts[index].length - partIndex);
      System.arraycopy(parts[index], partIndex, buffer, start, copied);
      partIndex += copied;

      if (partIndex >= parts[index].length) {
        partIndex = 0;
        index++;
      }

      return copied;
    }

    @Override
    public int read() {
      throw new UnsupportedOperationException();
    }
  }

  public static class Parts {
    public byte[][] parts;

    public Parts(byte[][] parts) {
      this.parts = parts;
    }

    public String toString() {
      List<String> result = new ArrayList<>();
      for (byte[] part : parts) {
        result.add("" + part.length);
      }
      return "{" + String.join(",", result) + "}";
    }
  }

  /**
   * An {@link InputStream} that returns exactly one byte per {@code read} call. Models the worst-case behavior of a
   * slow / TLS / heavily segmented client and forces {@code MultipartStream.reload} to iterate once per byte.
   */
  public static class TricklingInputStream extends InputStream {
    private final byte[] source;

    private int index;

    public TricklingInputStream(byte[] source) {
      this.source = source;
    }

    @Override
    public int read() {
      if (index >= source.length) {
        return -1;
      }

      return source[index++] & 0xFF;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) {
      if (index >= source.length) {
        return -1;
      }
      if (length == 0) {
        return 0;
      }

      buffer[offset] = source[index++];
      return 1;
    }
  }
}
