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
package org.lattejava.http.server;

/**
 * A generic interface that allows the HTTP Server to be instrumented.
 *
 * @author Brian Pontarelli
 */
public interface Instrumenter {
  /**
   * Called when a new client connection is accepted by the HTTP server.
   */
  void acceptedConnection();

  /**
   * Called when a new request is accepted by an HTTP worker. On HTTP/2 this is called once for each stream that is
   * handed to the handler.
   */
  void acceptedRequest();

  /**
   * Called when a client sends in a bad HTTP request. A bad request is one that cannot be handled by the HTTP server.
   * On HTTP/2 this is called once for each stream whose request is malformed, or that the server answers itself with
   * a 4xx status. A stream the client resets or the server refuses is not a bad request.
   */
  void badRequest();

  /**
   * Called when a client sends in chunked request data. HTTP/2 has no chunked transfer coding, so this is never called
   * for an HTTP/2 request.
   */
  void chunkedRequest();

  /**
   * Called when the server sends chunked response data. HTTP/2 has no chunked transfer coding, so this is never called
   * for an HTTP/2 response.
   */
  void chunkedResponse();

  /**
   * Called when a connection is closed due to an issue or a timeout. This should not count connections closed in
   * expected conditions such as a keep-alive timeout. On HTTP/2 this is called once for a connection the server ends
   * with a GOAWAY that carries an error, or evicts. A stream that is reset does not close the connection and is not
   * counted.
   */
  void connectionClosed();

  /**
   * Called when bytes are read from a client. The bytes are counted as they come off the connection, so on HTTP/2 they
   * include frame headers and control frames.
   *
   * @param bytes The number of bytes read.
   */
  void readFromClient(long bytes);

  /**
   * Called when the server listener is started. If you have a single listener, you will have one server started. If you
   * have two listeners, one for HTTP and one for HTTPS, you will have two servers started.
   */
  void serverStarted();

  /**
   * Signals that an HTTP worker has been started. There is one worker for each connection on HTTP/1.1 and on HTTP/2,
   * however many requests or streams the connection carries.
   */
  void workerStarted();

  /**
   * Signals that an HTTP worker has been stopped.
   */
  void workerStopped();

  /**
   * Called when bytes are written to a client. These are the bytes of the response body as the handler wrote them, on
   * HTTP/1.1 and on HTTP/2. Headers, framing and compression are not reflected.
   *
   * @param bytes The number of bytes written.
   */
  void wroteToClient(long bytes);
}
