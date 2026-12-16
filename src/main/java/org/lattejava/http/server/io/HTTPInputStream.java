/*
 * Copyright (c) 2024-2025, FusionAuth, All Rights Reserved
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
package org.lattejava.http.server.io;

import java.io.*;
import java.lang.System.Logger.Level;
import java.net.SocketException;
import java.util.*;
import java.util.zip.*;

import org.lattejava.http.*;
import org.lattejava.http.HTTPValues.*;
import org.lattejava.http.io.*;
import org.lattejava.http.io.PushbackInputStream;
import org.lattejava.http.server.*;

/**
 * An InputStream intended to read the HTTP request body.
 * <p>
 * This will handle fixed length requests, chunked requests as well as decompression if necessary.
 *
 * @author Brian Pontarelli
 */
public class HTTPInputStream extends InputStream {
  private static final System.Logger logger = System.getLogger(HTTPInputStream.class.getName());

  private final byte[] b1 = new byte[1];

  private final int chunkedBufferSize;

  private final Instrumenter instrumenter;

  private final int maxRequestChunkSize;

  private final int maxRequestHeaderSize;

  private final int maximumBytesToDrain;

  private final long maximumContentLength;

  private final PushbackInputStream pushbackInputStream;

  private final HTTPRequest request;

  private long bytesRead;

  private ChunkedInputStream chunkedDelegate;

  private boolean closed;

  private InputStream delegate;

  private boolean drained;

  // The body as it arrives, beneath the content decoders. Null when the body has no Content-Encoding to decode.
  private EncodedBodyInputStream encodedBody;

  // Read by the connection reaper thread to decide whether the client still owes body bytes.
  private volatile boolean finished;

  private InputStream framedDelegate;

  // The failure that stopped initialize() part way through. The decoders it was building may be missing, so a later
  // read would return the body as it arrived. Every later read throws this again instead.
  private Exception initializeFailure;

  private boolean initialized;

  private boolean trailersCopied;

  // Read by the connection after the handler fails, to tell a body the client stopped sending from other failures.
  private volatile boolean truncated;

  public HTTPInputStream(HTTPServerConfiguration configuration, HTTPRequest request, PushbackInputStream pushbackInputStream,
                         long maximumContentLength) {
    this.instrumenter = configuration.getInstrumenter();
    this.request = request;
    this.delegate = pushbackInputStream;
    this.pushbackInputStream = pushbackInputStream;
    this.chunkedBufferSize = configuration.getHTTP1Configuration().getChunkedBufferSize();
    this.maxRequestChunkSize = configuration.getHTTP1Configuration().getMaxRequestChunkSize();
    this.maxRequestHeaderSize = configuration.getMaxRequestHeaderSize();
    this.maximumBytesToDrain = configuration.getMaxBytesToDrain();
    this.maximumContentLength = maximumContentLength;
  }

  /**
   * Constructor for subclasses that represent a stream with no underlying delegate (e.g. the bodyless-request singleton
   * {@code EmptyHTTPInputStream}). All inherited fields are left null/zero; subclasses MUST override every public
   * method that would otherwise dereference them.
   */
  protected HTTPInputStream() {
    this.instrumenter = null;
    this.request = null;
    this.delegate = null;
    this.pushbackInputStream = null;
    this.chunkedBufferSize = 0;
    this.maxRequestChunkSize = 0;
    this.maxRequestHeaderSize = 0;
    this.maximumBytesToDrain = 0;
    this.maximumContentLength = 0;
  }

  @Override
  public void close() throws IOException {
    if (closed) {
      return;
    }

    closed = true;
    if (drained) {
      return;
    }

    drain();
  }

  /**
   * @return {@code true} once a read has reached the end of the request body. Safe to call from another thread.
   */
  public boolean isFinished() {
    return finished;
  }

  /**
   * @return {@code true} once a read has failed because the request body ended before all of it arrived: the client
   *     closed the connection part way through a fixed length body, the connection was reset or closed while the body
   *     was being read, or the HTTP/2 stream was reset. Safe to call from another thread.
   */
  public boolean isTruncated() {
    return truncated;
  }

  public int drain() throws IOException {
    if (drained) {
      return 0;
    }

    drained = true;

    // Fast-path: if the request carries no body, there is nothing to drain.
    // This covers both the case where nobody called read() yet (!initialized) and the case where
    // the handler called readAllBytes() / read() on a bodyless request (GET/HEAD) — both result in
    // an empty underlying stream, so allocating the skip buffer and looping is pointless.
    // Null guard: subclasses constructed via the no-arg constructor (EmptyHTTPInputStream) leave request null;
    // they MUST override drain() to avoid reaching here, but the guard makes the failure mode graceful if not.
    if (request == null || !request.hasBody()) {
      return 0;
    }

    // Drain the framed body, never the decompressed one. The framing (Content-Length or chunked) is what decides where
    // this request ends on the connection. A decompressor reports the end of the body as soon as the compressed data
    // ends, which may be before the end of the framed body. Any bytes left behind would be parsed as the next request.
    initializeFramedDelegate();

    // Read from the framed body from here on. A read after the drain then reports the end of the body, where a
    // decompressor would fail because its input is gone.
    delegate = framedDelegate;
    initialized = true;

    // This loop reads the framed body directly, so read() never sees these bytes and can't record how the body ended.
    // The truncated and finished state is recorded here as well, the same way read() records it. Don't replace this
    // loop with calls to read(). That would enforce the maximum request size on a body the handler ignored, and the
    // connection would be closed where it should be reused.
    int total = 0;
    byte[] skipBuffer = new byte[2048];
    while (true) {
      int skipped;
      try {
        skipped = framedDelegate.read(skipBuffer);
      } catch (EOFException | SocketException e) {
        // The body stopped before all of it arrived, or the connection was reset or closed. The connection reads this
        // to close without a response and not report a server error.
        truncated = true;
        throw e;
      }

      if (skipped < 0) {
        break;
      }

      total += skipped;

      if (total > maximumBytesToDrain) {
        throw new TooManyBytesToDrainException(total, maximumBytesToDrain);
      }
    }

    finished = true;
    copyTrailers();
    return total;
  }

  @Override
  public int read() throws IOException {
    var read = read(b1);
    if (read <= 0) {
      return read;
    }

    return b1[0] & 0xFF;
  }

  @Override
  public int read(byte[] b) throws IOException {
    return read(b, 0, b.length);
  }

  @Override
  public int read(byte[] b, int off, int len) throws IOException {
    if (len == 0) {
      return 0;
    }

    int read;
    try {
      // Thrown again inside this try so it's converted the same way it was the first time.
      if (initializeFailure instanceof IOException e) {
        throw e;
      } else if (initializeFailure instanceof RuntimeException e) {
        throw e;
      }

      if (!initialized) {
        try {
          initialize();
        } catch (IOException | RuntimeException e) {
          initializeFailure = e;
          throw e;
        }
      }

      // When a maximum content length has been specified, read at most one byte past the maximum so the streaming check
      // below can trip with a single boundary read. maximumContentLength is a long so the +1 cannot overflow at the int
      // boundary, but we still clamp against len via Math.min before casting back to int.
      int maxReadLen = maximumContentLength == -1
          ? len
          : (int) Math.min(len, maximumContentLength - bytesRead + 1L);
      read = delegate.read(b, off, maxReadLen);
    } catch (ZipException e) {
      // The gzip or deflate decoder rejected the body. That's bad client data, not a server failure.
      throw new ContentDecodingException("Unable to decode the request body using the Content-Encoding " + request.getContentEncodings() + ".", e);
    } catch (EOFException e) {
      // The whole body arrived and the decoder still wanted more: the compressed data is cut short, which is bad
      // client data like any other malformed encoding.
      if (encodedBody != null && encodedBody.ended) {
        throw new ContentDecodingException("Unable to decode the request body using the Content-Encoding " + request.getContentEncodings() + ". The encoded data ends early.", e);
      }

      // Otherwise the body itself stopped before all of it arrived.
      truncated = true;
      throw e;
    } catch (SocketException e) {
      // The connection was reset or closed part way through the body.
      truncated = true;
      throw e;
    }

    if (read > 0) {
      bytesRead += read;
    }

    // Throw an exception once we have read past the maximum configured content length,
    if (maximumContentLength != -1 && bytesRead > maximumContentLength) {
      String detailedMessage = "The maximum request size has been exceeded. The maximum request size is [" + maximumContentLength + "] bytes.";
      throw new ContentTooLargeException(maximumContentLength, detailedMessage);
    }

    if (read == -1) {
      finished = true;
      copyTrailers();
    }

    return read;
  }

  private void copyTrailers() {
    if (trailersCopied || chunkedDelegate == null) {
      return;
    }

    trailersCopied = true;
    for (var entry : chunkedDelegate.getTrailers().entrySet()) {
      for (String value : entry.getValue()) {
        request.addTrailer(entry.getKey(), value);
      }
    }
  }

  private void initialize() throws IOException {
    initialized = true;

    // hasBody means we are either using chunked transfer encoding or we have a non-zero Content-Length.
    // - An HTTP/2 stream may omit Content-Length (gRPC for example) and still carry a body, which ends at END_STREAM. Treat
    //   that request as one with a body so that its Content-Encoding is decoded.
    Long contentLength = request.getContentLength();
    boolean hasBody = request.hasBody() || (request.isHTTP2() && contentLength == null);
    if (hasBody) {
      initializeFramedDelegate();
      delegate = framedDelegate;

      // Now that we have the InputStream set up to read the body, handle decompression.
      // The request may contain more than one value, apply in reverse order.
      // - These are both using the default 512 buffer size.
      // - A body with no bytes at all is an empty body, whatever Content-Encoding it names. Nothing was encoded, so
      //   there is nothing to decode, and the decoders would fail on the missing header.
      List<String> contentEncodings = request.getContentEncodings();
      if (!contentEncodings.isEmpty()) {
        if (delegate.read(b1) == -1) {
          contentEncodings = List.of();
        } else {
          // The instrumenter is null because the connection's stream already counted this byte.
          var peeked = new PushbackInputStream(delegate, null);
          peeked.push(b1, 0, 1);
          delegate = peeked;
        }
      }

      for (String contentEncoding : contentEncodings.reversed()) {
        boolean deflate = contentEncoding.equalsIgnoreCase(ContentEncodings.Deflate);
        boolean gzip = contentEncoding.equalsIgnoreCase(ContentEncodings.Gzip);
        if ((deflate || gzip) && encodedBody == null) {
          // The decoders report a body that ends early with the same EOFException whether the encoded data was cut
          // short or the client stopped sending. Tracking the end of the body beneath them tells the two apart.
          encodedBody = new EncodedBodyInputStream(delegate);
          delegate = encodedBody;
        }

        if (deflate) {
          delegate = new InflaterInputStream(delegate);
        } else if (gzip) {
          delegate = new GZIPInputStream(delegate);
        }
      }

      // If we have a fixed length request that is reporting a contentLength larger than the configured maximum, fail early.
      // - Do this last so if anyone downstream wants to read from the InputStream it would work.
      // - Note that it is possible that the body is compressed which would mean the contentLength represents the compressed value.
      //   But when we decompress the bytes the result will be larger than the reported contentLength, so we can safely throw this exception.
      if (contentLength != null && maximumContentLength != -1 && contentLength > maximumContentLength) {
        String detailedMessage = "The maximum request size has been exceeded. The reported Content-Length is [" + contentLength + "] and the maximum request size is [" + maximumContentLength + "] bytes.";
        throw new ContentTooLargeException(maximumContentLength, detailedMessage);
      }
    } else {
      // This means that we did not find Content-Length or Transfer-Encoding on the request. Do not attempt to read from the InputStream.
      // - Note that the spec indicates it is plausible for a client to send an entity body and omit these two headers and the server can optionally
      //   read bytes until the end of the InputStream is reached. This would assume Connection: close was also sent because if we do not know
      //   how to delimit the request we cannot use a persistent connection.
      // - We aren't doing any of that - if the client wants to send bytes, it needs to send a Content-Length header, or specify Transfer-Encoding: chunked.
      // - An HTTP/2 request only gets here with a Content-Length of zero, so there is nothing to decode. The underlying
      //   HTTP2InputStream signals EOF at END_STREAM, so delegate through to pushbackInputStream rather than nullInputStream().
      if (request.isHTTP2()) {
        delegate = pushbackInputStream;
      } else {
        logger.log(Level.TRACE, "Client indicated it was NOT sending an entity-body in the request");
        delegate = InputStream.nullInputStream();
      }
    }
  }

  /**
   * Sets up the stream that reads the body as it is framed on the connection, before any decompression. Only call this
   * when the request has a body, which includes an HTTP/2 request with no Content-Length.
   */
  private void initializeFramedDelegate() {
    if (framedDelegate != null) {
      return;
    }

    // Transfer-Encoding always takes precedence over Content-Length. In practice if they were to both be present on
    // the request we would have removed Content-Length during validation to remove ambiguity. See HTTP1Connection.validatePreamble.
    if (request.isChunked()) {
      logger.log(Level.TRACE, "Client indicated it was sending an entity-body in the request. Handling body using chunked encoding.");
      ChunkedInputStream chunked = new ChunkedInputStream(pushbackInputStream, chunkedBufferSize, maxRequestChunkSize, maxRequestHeaderSize);
      chunkedDelegate = chunked;
      framedDelegate = chunked;
      if (instrumenter != null) {
        instrumenter.chunkedRequest();
      }
    } else if (request.isHTTP2()) {
      // HTTP/2 request: the frame layer (HTTP2Connection.handleData) enforces content-length against DATA frame
      // payload totals, and HTTP2InputStream signals EOF only when END_STREAM arrives (on DATA or on trailers HEADERS).
      // Wrapping in FixedLengthInputStream here would EOF at content-length bytes — before request trailers can be
      // delivered, breaking RFC 9113 §8.1 trailer semantics.
      framedDelegate = pushbackInputStream;
    } else {
      Long contentLength = request.getContentLength();
      logger.log(Level.TRACE, "Client indicated it was sending an entity-body in the request. Handling body using Content-Length header [{0}].", contentLength);
      framedDelegate = new FixedLengthInputStream(pushbackInputStream, contentLength);
    }
  }

  /**
   * Passes reads through to the body beneath the content decoders and records when that body reaches its end.
   */
  private static class EncodedBodyInputStream extends FilterInputStream {
    private boolean ended;

    private EncodedBodyInputStream(InputStream in) {
      super(in);
    }

    @Override
    public int read() throws IOException {
      int b = in.read();
      if (b == -1) {
        ended = true;
      }
      return b;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
      int read = in.read(b, off, len);
      if (read == -1) {
        ended = true;
      }
      return read;
    }
  }
}
