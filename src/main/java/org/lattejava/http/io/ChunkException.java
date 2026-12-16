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
package org.lattejava.http.io;

import module org.lattejava.http;

/**
 * Thrown when the framing of a chunked request body is invalid: a chunk size that is missing, too long to parse, or
 * larger than the configured maximum. The client sent it, so HTTP/1.1 answers with a {@code 400 Bad Request}.
 *
 * @author Brian Pontarelli
 */
public class ChunkException extends BadRequestException {
  public ChunkException(String message) {
    super(message);
  }
}
