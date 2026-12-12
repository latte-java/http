/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.server;

import module java.base;

/**
 * HTTP/2-specific server configuration: HPACK table size, flow-control window, stream concurrency, frame size, and
 * the frame-flood rate limits. Instantiated with defaults by
 * {@link HTTPServerConfiguration} and mutated through {@link HTTPServerConfiguration#withHTTP2(Consumer)}.
 * <p>
 * The maximum header-list size is not configured here; HTTP/2 derives it from the shared
 * {@link HTTPServerConfiguration#getMaxRequestHeaderSize()}.
 */
@SuppressWarnings("UnusedReturnValue")
public class HTTP2Configuration {
  // The largest array the JVM is sure to allocate.
  private static final int MAX_INITIAL_WINDOW_SIZE = Integer.MAX_VALUE - 8;

  private final HTTP2RateLimits rateLimits = new HTTP2RateLimits();

  private int connectionWindowSize = 1_048_576;

  private int headerTableSize = 4096;

  private int initialWindowSize = 65535;

  private int maxConcurrentStreams = 100;

  private int maxFrameSize = 16384;

  /**
   * @return The connection-level receive flow-control window advertised to the client. Defaults to 1 MB.
   */
  public int getConnectionWindowSize() {
    return connectionWindowSize;
  }

  /**
   * @return The HPACK header-table size advertised in the initial SETTINGS frame. Defaults to 4096.
   */
  public int getHeaderTableSize() {
    return headerTableSize;
  }

  /**
   * @return The initial stream-level flow-control window advertised to the client. Defaults to 65535.
   */
  public int getInitialWindowSize() {
    return initialWindowSize;
  }

  /**
   * @return The maximum number of concurrent streams allowed per connection. Defaults to 100.
   */
  public int getMaxConcurrentStreams() {
    return maxConcurrentStreams;
  }

  /**
   * @return The maximum frame payload the server will receive. Defaults to 16384.
   */
  public int getMaxFrameSize() {
    return maxFrameSize;
  }

  /**
   * @return The frame-flood rate limits. Never null.
   */
  public HTTP2RateLimits getRateLimits() {
    return rateLimits;
  }

  /**
   * Sets the connection-level receive flow-control window advertised to the client (RFC 9113 §6.9): the request-body
   * bytes a client may have in flight across all streams on one connection. Raise it for high-throughput uploads over
   * high-latency links. Defaults to 1 MB.
   * <p>
   * This window is reopened as request-body bytes arrive, not as handlers read them, so it does not bound the memory a
   * connection uses for request bodies. The stream window does: see {@link #withInitialWindowSize(int)}.
   *
   * @param connectionWindowSize the window in octets, in [65535, 2^31-1].
   * @return this.
   */
  public HTTP2Configuration withConnectionWindowSize(int connectionWindowSize) {
    if (connectionWindowSize < 65_535) {
      throw new IllegalArgumentException("connectionWindowSize must be in [65535, " + Integer.MAX_VALUE + "]. The protocol cannot shrink the connection window below its initial default. Got [" + connectionWindowSize + "]");
    }
    this.connectionWindowSize = connectionWindowSize;
    return this;
  }

  /**
   * Sets the HPACK header-table size advertised in the initial SETTINGS frame.
   *
   * @param size The header table size in bytes.
   * @return This.
   */
  public HTTP2Configuration withHeaderTableSize(int size) {
    if (size < 0) {
      throw new IllegalArgumentException("The HTTP/2 header table size must not be negative. Got [" + size + "]");
    }

    this.headerTableSize = size;
    return this;
  }

  /**
   * Sets the initial stream-level flow-control window advertised to the client (RFC 9113 §6.9.2): the request-body
   * bytes a client may send on one stream ahead of the handler reading them. Defaults to 65535.
   * <p>
   * The server holds the bytes a handler has not read yet in memory, and reopens the window only as the handler reads.
   * This window is therefore the most request-body memory one stream uses, and this window times
   * {@link #withMaxConcurrentStreams(int)} is the most one connection uses: about 6.5 MB at the defaults. Raising it
   * speeds up uploads over high-latency links at the cost of that memory.
   * <p>
   * A client that has not acknowledged the server's settings yet may send up to 65535 bytes on a stream, so until it
   * does, each stream can hold that much when this is set lower.
   *
   * @param size The initial window size in bytes, in [0, 2147483639]. The upper limit is the
   *             largest buffer the server can hold a window's worth of bytes in.
   * @return This.
   */
  public HTTP2Configuration withInitialWindowSize(int size) {
    if (size < 0) {
      throw new IllegalArgumentException("The HTTP/2 initial window size must not be negative. Got [" + size + "]");
    }

    if (size > MAX_INITIAL_WINDOW_SIZE) {
      throw new IllegalArgumentException("The HTTP/2 initial window size must not be larger than [" + MAX_INITIAL_WINDOW_SIZE + "]. Got [" + size + "]");
    }

    this.initialWindowSize = size;
    return this;
  }

  /**
   * Sets the maximum number of concurrent streams allowed per connection.
   *
   * @param n The maximum number of concurrent streams.
   * @return This.
   */
  public HTTP2Configuration withMaxConcurrentStreams(int n) {
    if (n < 0) {
      throw new IllegalArgumentException("The HTTP/2 max concurrent streams must not be negative. Got [" + n + "]");
    }

    this.maxConcurrentStreams = n;
    return this;
  }

  /**
   * Sets the maximum frame payload the server will receive. Must be in the range [16384, 16777215] per RFC 9113
   * §6.5.2.
   *
   * @param size The maximum frame size in bytes.
   * @return This.
   */
  public HTTP2Configuration withMaxFrameSize(int size) {
    if (size < 16384 || size > 16777215) {
      throw new IllegalArgumentException("The HTTP/2 max frame size [" + size + "] must be in the range [16384, 16777215].");
    }

    this.maxFrameSize = size;
    return this;
  }

  /**
   * Configures the frame-flood rate limits.
   *
   * @param consumer A consumer that receives the always-present {@link HTTP2RateLimits} to mutate.
   * @return This.
   */
  public HTTP2Configuration withRateLimits(Consumer<HTTP2RateLimits> consumer) {
    Objects.requireNonNull(consumer, "You cannot pass a null HTTP/2 rate limits consumer");
    consumer.accept(rateLimits);
    return this;
  }
}
