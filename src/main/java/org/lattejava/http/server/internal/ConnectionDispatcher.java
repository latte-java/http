/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server.internal;

import module java.base;
import module org.lattejava.http;

import java.lang.System.Logger.Level;

/**
 * Runs on the per-connection virtual thread. Performs protocol selection (the TLS-ALPN handshake or the h2c preface
 * peek) off the accept thread, then delegates to the resolved
 * {@link org.lattejava.http.server.internal.h1.HTTP1Connection} or
 * {@link org.lattejava.http.server.internal.h2.HTTP2Connection}.
 * <p>
 * It implements {@link HTTPConnection} so {@link HTTPServerAcceptorThread} can register it with the reaper the instant
 * the connection is accepted — before the blocking negotiation runs. Until the delegate exists, {@link #check(long)}
 * returns null (healthy) so the reaper's throughput check does not evict an in-progress handshake; the handshake is
 * bounded instead by the socket {@code SO_TIMEOUT}.
 *
 * @author Brian Pontarelli
 */
public class ConnectionDispatcher implements HTTPConnection {
  private static final System.Logger logger = System.getLogger(ConnectionDispatcher.class.getName());

  private final HTTPServerConfiguration configuration;

  private final HTTPContext context;

  private final Instrumenter instrumenter;

  private final HTTPListenerConfiguration listener;

  private final Socket socket;

  private final long startInstant;

  private final Throughput throughput;

  private volatile HTTPConnection delegate;

  public ConnectionDispatcher(Socket socket, HTTPServerConfiguration configuration, HTTPContext context,
                              Instrumenter instrumenter, HTTPListenerConfiguration listener, Throughput throughput) {
    this.socket = socket;
    this.configuration = configuration;
    this.context = context;
    this.instrumenter = instrumenter;
    this.listener = listener;
    this.throughput = throughput;
    this.startInstant = System.currentTimeMillis();
  }

  @Override
  public EvictionReason check(long now) {
    // Until protocol selection resolves, negotiation is bounded by the socket's initial-read SO_TIMEOUT - never
    // reaper-evicted (the old Negotiating exemption).
    return delegate != null ? delegate.check(now) : null;
  }

  @Override
  public void evict(EvictionReason reason) {
    if (delegate != null) {
      delegate.evict(reason);
    }
  }

  @Override
  public long getHandledRequests() {
    return delegate != null ? delegate.getHandledRequests() : 0;
  }

  @Override
  public Socket getSocket() {
    return socket;
  }

  @Override
  public long getStartInstant() {
    return delegate != null ? delegate.getStartInstant() : startInstant;
  }

  @Override
  public void run() {
    try {
      delegate = ProtocolSelector.select(socket, configuration, context, instrumenter, listener, throughput);
      if (delegate == null) {
        // Protocol selection rejected the client (negotiated and spoken protocols disagreed) and already closed the
        // socket. Nothing left to run; the reaper removes this now-dead thread on its next pass.
        return;
      }
      delegate.run();
    } catch (IOException e) {
      // Protocol selection failed: TLS handshake error, h2c-preface peek error, or a slow-loris client that never
      // finished the handshake within the initial-read SO_TIMEOUT. Close the socket so the file descriptor does not
      // leak; the reaper removes this now-dead thread on its next pass.
      logger.log(Level.DEBUG, "Protocol selection failed; closing socket", e);
      try {
        socket.close();
      } catch (IOException ignore) {
      }
    } finally {
      // The reaper keeps this dispatcher until its next pass, up to two seconds after the connection ends. Dropping the
      // delegate lets its buffers be collected now; otherwise a burst of short connections can fill the heap.
      delegate = null;
    }
  }

  @Override
  public void shutdown() {
    HTTPConnection current = delegate;
    if (current != null) {
      current.shutdown();
      return;
    }

    // Protocol selection is still blocked in the TLS handshake or the preface sniff, so no request has started.
    // Closing the socket ends that read at once; left alone, it would hold the shutdown until the initial-read
    // timeout. If selection finishes just before the close, the delegate runs on a closed socket and exits on its
    // first read or write.
    try {
      socket.close();
    } catch (IOException ignore) {
    }
  }
}
