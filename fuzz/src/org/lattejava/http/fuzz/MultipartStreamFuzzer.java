/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.FileInfo;
import org.lattejava.http.HTTPProcessingException;
import org.lattejava.http.ParseException;
import org.lattejava.http.io.MultipartConfiguration;
import org.lattejava.http.io.MultipartFileUploadPolicy;
import org.lattejava.http.io.MultipartStreamProcessor;

/**
 * Parses a multipart body with file uploads allowed. The first line of the input, up to the first line feed, is the
 * boundary and the rest is the body. Uploaded files are written to a temporary directory that is emptied after every
 * input.
 */
public class MultipartStreamFuzzer {
  private static final Path TEMPORARY_DIRECTORY;

  static {
    try {
      TEMPORARY_DIRECTORY = Files.createTempDirectory("latte-http-fuzz-multipart");
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  public static void fuzzerTestOneInput(byte[] data) {
    int lineFeed = 0;
    while (lineFeed < data.length && data[lineFeed] != '\n') {
      lineFeed++;
    }

    // HTTPRequest rejects a multipart request with no boundary before the body is parsed
    if (lineFeed == 0 || lineFeed == data.length) {
      return;
    }

    // The boundary is a parameter of the Content-Type header, so it is limited to what a header value can hold
    byte[] boundary = Arrays.copyOfRange(data, 0, lineFeed);
    if (HeaderValues.toHeaderValue(boundary) == null) {
      return;
    }

    byte[] body = Arrays.copyOfRange(data, lineFeed + 1, data.length);

    var processor = new MultipartStreamProcessor();
    processor.setMultipartConfiguration(new MultipartConfiguration().withFileUploadPolicy(MultipartFileUploadPolicy.Allow)
                                                                    .withTemporaryFileLocation(TEMPORARY_DIRECTORY.toString()));

    Map<String, List<String>> parameters = new HashMap<>();
    List<FileInfo> files = new ArrayList<>();
    try {
      processor.process(new ShortReadInputStream(body, 1 + data.length % 257), parameters, files, boundary);
    } catch (ParseException e) {
      // Caught on its own so that this compiles whichever exception it extends.
      return e.getClass().getName();
    } catch (HTTPProcessingException e) {
      // An invalid or oversized multipart body, answered with the exception's status (400 for a ParseException).
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    } finally {
      processor.deleteTemporaryFiles();
    }

    // The server deletes the uploaded files once the handler returns, so nothing may be left behind
    try (Stream<Path> left = Files.list(TEMPORARY_DIRECTORY)) {
      List<Path> paths = left.toList();
      if (!paths.isEmpty()) {
        throw new IllegalStateException("Temporary files were not deleted " + paths);
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
