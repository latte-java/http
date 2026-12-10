/*
 * Copyright (c) 2025, FusionAuth, All Rights Reserved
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
package org.lattejava.http.io;

import module java.base;
import module org.lattejava.http;

/**
 * An HTTP input stream processor that can handle a <code>Content-Type: multipart/form-data</code>.
 * <p>
 * This implementation is configurable.
 *
 * @author Daniel DeGroff
 */
public class MultipartStreamProcessor {
  private static final System.Logger logger = System.getLogger(MultipartStreamProcessor.class.getName());

  private MultipartConfiguration multipartConfiguration;

  private MultipartFileManager multipartFileManager;

  /**
   * Deletes the temporary files this processor created, when the multipart configuration has
   * {@link MultipartConfiguration#isDeleteTemporaryFiles()} enabled. The server calls this after the request handler
   * returns, using the request-scoped configuration, so a handler may disable deletion for its own request. Failures are
   * logged and do not stop the remaining deletions.
   */
  public void deleteTemporaryFiles() {
    if (multipartFileManager == null || !getMultiPartConfiguration().isDeleteTemporaryFiles()) {
      return;
    }

    for (var file : multipartFileManager.getTemporaryFiles()) {
      try {
        logger.log(System.Logger.Level.DEBUG, "Delete temporary file [{0}]", file);
        Files.deleteIfExists(file);
      } catch (Exception e) {
        logger.log(System.Logger.Level.ERROR, "Unable to delete temporary file. [" + file + "]", e);
      }
    }
  }

  /**
   * @return the multipart configuration that will be used for this processor.
   */
  public MultipartConfiguration getMultiPartConfiguration() {
    if (multipartConfiguration == null) {
      multipartConfiguration = new MultipartConfiguration();
    }

    return multipartConfiguration;
  }

  public MultipartFileManager getMultipartFileManager() {
    if (multipartFileManager == null) {
      getMultiPartConfiguration();
      multipartFileManager = new DefaultMultipartFileManager(Paths.get(multipartConfiguration.getTemporaryFileLocation()), multipartConfiguration.getTemporaryFilenamePrefix(), multipartConfiguration.getTemporaryFilenameSuffix());
    }

    return multipartFileManager;
  }

  /**
   * Processes a multipart body.
   *
   * @param inputStream The body.
   * @param parameters  The map to add form parameters to.
   * @param files       The list to add uploaded files to.
   * @param boundary    The boundary from the request's {@code Content-Type}.
   * @throws IOException         If the body can't be read.
   * @throws BadRequestException If the boundary is too long for the configured multipart buffer, which must hold at
   *                             least two boundaries.
   */
  public void process(InputStream inputStream, Map<String, List<String>> parameters, List<FileInfo> files, byte[] boundary)
      throws IOException {
    // The boundary comes from the client, so a boundary MultipartStream can't buffer is a bad request, not a server
    // error. RFC 2046 §5.1.1 caps boundaries at 70 characters, far below the default buffer's limit.
    int bufferSize = getMultiPartConfiguration().getMultipartBufferSize();
    if (boundary.length * 2 > bufferSize) {
      throw new BadRequestException("The multipart boundary length [" + boundary.length + "] exceeds the maximum of [" + (bufferSize / 2) + "] for the configured multipart buffer size.");
    }

    // Lazily construct the file manager based upon the configuration;
    new MultipartStream(inputStream, boundary, getMultipartFileManager(), getMultiPartConfiguration()).process(parameters, files);
  }

  public void setMultipartConfiguration(MultipartConfiguration multipartConfiguration) {
    Objects.requireNonNull(multipartConfiguration);
    this.multipartConfiguration = multipartConfiguration;
  }
}
