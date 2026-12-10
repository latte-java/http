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

import module java.base;
import module org.lattejava.http;

import java.lang.System.Logger.Level;

import org.lattejava.http.io.MultipartConfiguration;
import org.lattejava.http.io.MultipartFileUploadPolicy;
import org.lattejava.http.server.internal.*;

/**
 * The server bro!
 *
 * @author Brian Pontarelli
 */
@SuppressWarnings("unused")
public class HTTPServer implements Closeable, Configurable<HTTPServer> {
  private static final System.Logger logger = System.getLogger(HTTPServer.class.getName());

  private final List<HTTPServerAcceptorThread> servers = new ArrayList<>();

  private HTTPServerConfiguration configuration = new HTTPServerConfiguration();

  private volatile HTTPContext context;

  /**
   * Shuts down every listener and resets the server so that {@link #start()} can be called again. Safe to call on a
   * server that was never started or whose start failed.
   * <p>
   * This method blocks while requests in flight finish, for up to the configured shutdown duration, and then interrupts
   * whatever is left. A handler that calls it from its own request thread always waits the full duration, because its
   * own request is one of the requests in flight and can't finish until this method returns. To shut down from a
   * handler, call this method from another thread so the handler can return and send its response.
   */
  @Override
  public synchronized void close() {
    long start = System.currentTimeMillis();
    long shutdownDuration = configuration.getShutdownDuration().toMillis();
    logger.log(Level.INFO, "HTTP server shutdown requested. Attempting to close each listener. Wait up to [{0}] ms.", shutdownDuration);

    // First, shutdown all the threads
    for (HTTPServerAcceptorThread thread : servers) {
      thread.shutdown();
    }

    // Next, try joining on them. Each listener waits up to the shutdown duration for its in-flight requests and then
    // interrupts the rest, so allow a short grace past the deadline for that to finish.
    long deadline = start + shutdownDuration + 1_000;
    boolean interrupted = false;
    for (Thread thread : servers) {
      long remaining = deadline - System.currentTimeMillis();
      if (remaining <= 0) {
        break;
      }

      try {
        thread.join(remaining);
      } catch (InterruptedException e) {
        // Keep joining on the rest, and restore the interrupt below. A handler that calls close() is interrupted here
        // when the shutdown duration runs out, and it must still see that interrupt once close() returns.
        interrupted = true;
      }
    }

    if (interrupted) {
      Thread.currentThread().interrupt();
    }

    // Reset so a later start() builds fresh listeners rather than returning early
    servers.clear();
    context = null;

    logger.log(Level.INFO, "HTTP server shutdown successfully.");
  }

  @Override
  public HTTPServerConfiguration configuration() {
    return configuration;
  }

  /**
   * @return The actual port the first listener is bound to. Useful when the listener was configured with port 0
   *     (OS-assigned). Returns -1 if the server has not been started.
   */
  public int getActualPort() {
    if (servers.isEmpty()) {
      return -1;
    }
    return servers.get(0).getActualPort();
  }

  /**
   * @return The HTTP Context or null if the server hasn't been started yet, its start failed, or it was closed.
   */
  public HTTPContext getContext() {
    return context;
  }

  /**
   * Binds every configured listener and starts accepting connections. Calling this on a server that is already running
   * does nothing. If any listener fails to start, the listeners that did start are shut down, the server is left in the
   * same state as one that was never started, and an {@link IllegalStateException} is thrown. The server can then be
   * started again, for example after changing its listeners.
   *
   * @return This.
   */
  public synchronized HTTPServer start() {
    if (context != null) {
      return this;
    }

    validateConfiguration();

    logger.log(Level.INFO, "Starting the HTTP server. Buckle up!");

    // Only publish the context once every listener is bound, so a failed start leaves no stale context behind
    HTTPContext newContext = new HTTPContext(configuration.getBaseDir());

    try {
      for (HTTPListenerConfiguration listener : configuration.getListeners()) {
        HTTPServerAcceptorThread server = new HTTPServerAcceptorThread(configuration, newContext, listener);
        servers.add(server);
        server.start();
        logger.log(Level.INFO, "HTTP server listening on port [{0,number,#}]", listener.getPort());
      }

      context = newContext;
      logger.log(Level.INFO, "HTTP server started successfully");
    } catch (Exception e) {
      logger.log(Level.ERROR, "Unable to start the HTTP server because one of the listeners threw an exception.", e);

      // Clean up the threads that did start
      close();

      throw new IllegalStateException("Unable to start the HTTP server because one of the listeners threw an exception.", e);
    }

    return this;
  }

  /**
   * Specify the full configuration object for the server rather than using the {@code with} builder methods.
   *
   * @param configuration The configuration for the server.
   * @return This.
   */
  public HTTPServer withConfiguration(HTTPServerConfiguration configuration) {
    this.configuration = configuration;
    return this;
  }

  private void validateConfiguration() {
    MultipartConfiguration multipart = configuration.getMultipartConfiguration();

    // No file uploads → maxFileSize is irrelevant.
    if (multipart.getFileUploadPolicy() != MultipartFileUploadPolicy.Allow) {
      return;
    }

    long maxFileSize = multipart.getMaxFileSize();
    // getMaxRequestBodySize never returns null because HTTPServerConfiguration.withMaxRequestBodySize always seeds the "*" fallback key.
    long effectiveCap = HTTPTools.getMaxRequestBodySize("multipart/form-data", configuration.getMaxRequestBodySize());

    // -1 means unlimited.
    if (effectiveCap == -1) {
      return;
    }

    if (maxFileSize > effectiveCap) {
      throw new IllegalStateException("The MultipartConfiguration maxFileSize [" + maxFileSize + "] must not exceed the maxRequestBodySize for [multipart/form-data], which resolves to [" + effectiveCap + "]. Either lower maxFileSize or raise maxRequestBodySize for [multipart/form-data] (or its wildcard parent).");
    }
  }
}
