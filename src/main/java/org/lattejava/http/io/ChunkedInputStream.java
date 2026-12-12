/*
 * Copyright (c) 2022-2026, FusionAuth, All Rights Reserved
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

import org.lattejava.http.ParseException;

/**
 * A filter InputStream that handles the chunked body while passing the body bytes down to the delegate stream.
 *
 * @author Brian Pontarelli
 */
public class ChunkedInputStream extends InputStream {
  // RFC 9112 §7.1 chunk-size is a hex number. Integer.MAX_VALUE is "7FFFFFFF" (8 hex chars); any 8-char value starting with 8..F would
  // wrap to a negative int after parseInt, and 0x100000000 would truncate to 0 and collide with the terminator chunk. Capping the hex
  // string at 7 chars keeps the parsed value in [0, 0x0FFFFFFF] and eliminates every overflow path without needing to parse as long.
  // See docs/design/2026-04-20-audit.md Vuln 2.
  private static final int MaxHeaderSizeHexLength = 7;

  private static final Set<ChunkedBodyState> ChunkExtensionStates = EnumSet.of(ChunkedBodyState.ChunkExtensionBWS,
      ChunkedBodyState.ChunkExtensionStart, ChunkedBodyState.ChunkExtensionName, ChunkedBodyState.ChunkExtensionNameBWS,
      ChunkedBodyState.ChunkExtensionValueSep, ChunkedBodyState.ChunkExtensionValue,
      ChunkedBodyState.ChunkExtensionQuotedValue, ChunkedBodyState.ChunkExtensionQuotedPair,
      ChunkedBodyState.ChunkExtensionQuotedValueEnd);

  private final byte[] b1 = new byte[1];

  private final byte[] buffer;

  private final PushbackInputStream delegate;

  private final StringBuilder headerSizeHex = new StringBuilder();

  private final int maxChunkSize;

  private final int maxMetadataSize;

  private int bufferIndex;

  private int bufferLength;

  private int chunkBytesRead;

  private int chunkBytesRemaining;

  private int chunkSize;

  private ChunkedBodyState state = ChunkedBodyState.ChunkSize;

  private long trailerBytes;

  private Map<String, List<String>> trailers;

  private long unpaidExtensionBytes;

  /**
   * Creates a chunked input stream with no limit on the size of chunk extensions and trailers.
   *
   * @param delegate     The stream to read the chunked body from.
   * @param bufferSize   The size of the read buffer.
   * @param maxChunkSize The maximum size of a single chunk.
   */
  public ChunkedInputStream(PushbackInputStream delegate, int bufferSize, int maxChunkSize) {
    this(delegate, bufferSize, maxChunkSize, -1);
  }

  /**
   * Creates a chunked input stream.
   *
   * @param delegate        The stream to read the chunked body from.
   * @param bufferSize      The size of the read buffer.
   * @param maxChunkSize    The maximum size of a single chunk.
   * @param maxMetadataSize The limit in bytes on chunk extensions and on the trailer section, or -1 for no limit.
   *                        Neither counts toward the body size, so this keeps them from growing without bound. The
   *                        extension on a single chunk may not be larger than this. Across chunks, the extension bytes
   *                        may run at most this far ahead of the data bytes: each byte of chunk data pays for one
   *                        extension byte, and the extension bytes left unpaid carry over to the next chunk. Chunk
   *                        data beyond what is unpaid isn't kept as credit for later chunks. Going over throws a
   *                        {@link ContentTooLargeException}, since extensions are part of the body. The trailer
   *                        section has its own total of this size, and going over it throws a
   *                        {@link RequestHeadersTooLargeException}, since trailers are fields.
   */
  public ChunkedInputStream(PushbackInputStream delegate, int bufferSize, int maxChunkSize, int maxMetadataSize) {
    this.delegate = delegate;
    this.buffer = new byte[bufferSize];
    this.maxChunkSize = maxChunkSize;
    this.maxMetadataSize = maxMetadataSize;
  }

  public Map<String, List<String>> getTrailers() {
    return trailers == null ? Map.of() : trailers;
  }

  @Override
  public int read(byte[] destination, int dOff, int dLen) throws IOException {
    Objects.checkFromIndexSize(dOff, dLen, destination.length);
    if (dLen == 0) {
      return 0;
    }

    // dOff and dLen describe a region of the destination. dEnd is the index one past that region; dIndex walks toward it.
    int dEnd = dOff + dLen;
    int dIndex = dOff;
    while (dIndex < dEnd) {
      if (state == ChunkedInputStream.ChunkedBodyState.Complete) {
        pushBackOverReadBytes();
        break;
      }

      // Read some more if we are out of bytes
      if (bufferIndex >= bufferLength) {
        bufferIndex = 0;
        bufferLength = delegate.read(buffer);

        // The delegate hit EOF before the terminating 0-length chunk. A truncated chunked body is a parse error, not a
        // clean end-of-message; without this guard the loop would re-read the exhausted delegate forever (delegate.read
        // keeps returning -1), spinning at 100% CPU. Mirrors the EOF guard in parseTrailers().
        if (bufferLength < 0) {
          throw new ParseException("Unexpected end of stream while reading a chunked body.");
        }
      }

      // Process the buffer
      while (bufferIndex < bufferLength && dIndex < dEnd) {
        ChunkedBodyState nextState;
        try {
          nextState = state.next(buffer[bufferIndex], chunkSize, chunkBytesRead);
        } catch (ParseException e) {
          // This allows us to add the index to the exception. Useful for debugging.
          e.setIndex(bufferIndex);
          throw e;
        }

        // We have reached the end of the encoded payload. Push back any additional bytes read.
        if (state == ChunkedBodyState.Complete) {
          state = nextState;
          bufferIndex++;
          pushBackOverReadBytes();
          break;
        }

        // Capture the character to calculate the next chunk size
        if (nextState == ChunkedBodyState.ChunkSize) {
          if (headerSizeHex.length() >= MaxHeaderSizeHexLength) {
            throw new ChunkException("Chunk size hex exceeds the maximum length of [" + MaxHeaderSizeHexLength + "] characters.");
          }

          headerSizeHex.appendCodePoint(buffer[bufferIndex]);
          state = nextState;
          bufferIndex++;
          continue;
        }

        // We have found the chunk, this means we can now convert the captured chunk size bytes and then try and read the chunk.
        if (state != ChunkedBodyState.Chunk && nextState == ChunkedBodyState.Chunk) {
          if (headerSizeHex.isEmpty()) {
            throw new ChunkException("Chunk size is missing");
          }

          // This is the start of a chunk, so set the size and counter and reset the size hex string. The MaxHeaderSizeHexLength cap above
          // guarantees the parsed int is non-negative; the config-driven check below bounds it to what the server is willing to accept.
          chunkSize = Integer.parseInt(headerSizeHex, 0, headerSizeHex.length(), 16);
          if (chunkSize > maxChunkSize) {
            throw new ChunkException("Chunk size [" + chunkSize + "] exceeds the configured maximum of [" + maxChunkSize + "] bytes.");
          }

          chunkBytesRead = 0;
          chunkBytesRemaining = chunkSize;
          headerSizeHex.delete(0, headerSizeHex.length());

          // Each byte of data in this chunk pays for one extension byte. Whatever is left unpaid carries over to the
          // next chunk. A chunk with more data than extension bytes owed doesn't earn credit toward later extensions.
          unpaidExtensionBytes = Math.max(0, unpaidExtensionBytes - chunkSize);

          // A chunk size of 0 indicates this is the terminating chunk. Parse the trailer section directly from our own
          // buffer (feeding the shared field parser and reloading from the delegate as needed).
          if (chunkSize == 0) {
            parseTrailers();
            state = ChunkedBodyState.Complete;
            break;
          }
        }

        int lengthToCopy;
        if (chunkBytesRemaining > 0) {
          // Copy the smallest of: what is left in the chunk, what is left in our buffer, and what is left in the destination region.
          int remainingInBuffer = bufferLength - bufferIndex;
          lengthToCopy = Math.min(Math.min(chunkBytesRemaining, remainingInBuffer), dEnd - dIndex);
        } else {
          // Nothing to do, continue to the next state. Chunk extensions are parsed and discarded, but they still count
          // toward the metadata limit so an endless extension can't hold the request open.
          if (maxMetadataSize != -1 && ChunkExtensionStates.contains(nextState)) {
            countExtensionByte();
          }

          state = nextState;
          bufferIndex++;
          continue;
        }

        // Copy 'lengthToCopy' to the destination buffer
        System.arraycopy(buffer, bufferIndex, destination, dIndex, lengthToCopy);
        bufferIndex += lengthToCopy;
        chunkBytesRead += lengthToCopy;
        chunkBytesRemaining -= lengthToCopy;
        dIndex += lengthToCopy;
        state = nextState;
      }
    }

    int total = dIndex - dOff;
    return total == 0 ? -1 : total;
  }

  @Override
  public int read() throws IOException {
    var read = read(b1);
    if (read <= 0) {
      return read;
    }

    return b1[0] & 0xFF;
  }

  private void addTrailer(String name, String value) {
    // The FSM guarantees a non-empty token name; case-fold for lookup and storage.
    String lower = HTTPTools.asciiLowerCase(name);
    if (HTTPValues.ForbiddenTrailers.Names.contains(lower)) {
      // RFC 9110 §6.5.1 forbidden trailers are silently dropped.
      return;
    }

    if (trailers == null) {
      trailers = new HashMap<>();
    }

    trailers.computeIfAbsent(lower, _ -> new ArrayList<>()).add(value);
  }

  private void countExtensionByte() {
    unpaidExtensionBytes++;
    if (unpaidExtensionBytes > maxMetadataSize) {
      String detailedMessage = "The chunk extensions in a chunked request body are too large for the amount of body data received. Extension bytes may run ahead of body data bytes by at most [" + maxMetadataSize + "] bytes.";
      throw new ContentTooLargeException(maxMetadataSize, detailedMessage);
    }
  }

  private void countTrailerBytes(int count) {
    trailerBytes += count;
    if (trailerBytes > maxMetadataSize) {
      String detailedMessage = "The maximum size of the trailer section in a chunked request body has been exceeded. The maximum size is [" + maxMetadataSize + "] bytes.";
      throw new RequestHeadersTooLargeException(maxMetadataSize, detailedMessage);
    }
  }

  private void parseTrailers() throws IOException {
    // RFC 9112 §7.1.2: trailer-fields use the same syntax as header-fields. Feed the shared parser from our own buffer,
    // reloading from the delegate when it drains, until the bare CRLF that ends the trailer section.
    HTTPFieldParser parser = new HTTPFieldParser();
    FieldConsumer consumer = this::addTrailer;

    while (!parser.isComplete()) {
      if (bufferIndex >= bufferLength) {
        bufferIndex = 0;
        bufferLength = delegate.read(buffer);
        if (bufferLength < 0) {
          throw new ParseException("Unexpected end of stream while reading chunked trailers.");
        }
      }

      int consumed = parser.feed(buffer, bufferIndex, bufferLength - bufferIndex, consumer);
      bufferIndex += consumed;
      if (maxMetadataSize != -1) {
        countTrailerBytes(consumed);
      }
    }

    // Anything past the trailer section's terminating CRLF belongs to the next message; push it back to the delegate.
    pushBackOverReadBytes();
  }

  private void pushBackOverReadBytes() {
    int leftOver = bufferLength - bufferIndex;
    if (leftOver > 0) {
      delegate.push(buffer, bufferIndex, leftOver);

      // Move the pointer to the end of the buffer, We have used up the bytes by pushing them back.
      bufferIndex = bufferLength;
    }
  }


  /**
   * Parser states for a chunked body. Chunk extensions follow RFC 9112 §7.1.1:
   * {@code chunk-ext = *( BWS ";" BWS chunk-ext-name [ BWS "=" BWS chunk-ext-val ] )} where
   * {@code chunk-ext-val = token / quoted-string}. Extensions are validated and discarded.
   */
  public enum ChunkedBodyState {
    /**
     * Whitespace (BWS) after the chunk size or an extension, which must be followed by {@code ;}.
     */
    ChunkExtensionBWS {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == ';') {
          return ChunkExtensionStart;
        } else if (isWhitespace(ch)) {
          return ChunkExtensionBWS;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },
    ChunkExtensionStart {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '\r') {
          return ChunkExtensionCR;
        } else if (isWhitespace(ch)) {
          return ChunkExtensionStart;
        } else if (HTTPTools.isTokenCharacter(ch)) {
          return ChunkExtensionName;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },
    ChunkExtensionName {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '\r') {
          return ChunkExtensionCR;
        } else if (ch == '=') {
          return ChunkExtensionValueSep;
        } else if (ch == ';') {
          return ChunkExtensionStart;
        } else if (isWhitespace(ch)) {
          return ChunkExtensionNameBWS;
        } else if (HTTPTools.isTokenCharacter(ch)) {
          return ChunkExtensionName;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },
    /**
     * Whitespace (BWS) after an extension name, which must be followed by {@code =} or {@code ;}.
     */
    ChunkExtensionNameBWS {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '=') {
          return ChunkExtensionValueSep;
        } else if (ch == ';') {
          return ChunkExtensionStart;
        } else if (isWhitespace(ch)) {
          return ChunkExtensionNameBWS;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },
    ChunkExtensionValueSep {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '\r') {
          return ChunkExtensionCR;
        } else if (ch == ';') {
          return ChunkExtensionStart;
        } else if (ch == '"') {
          return ChunkExtensionQuotedValue;
        } else if (isWhitespace(ch)) {
          return ChunkExtensionValueSep;
        } else if (HTTPTools.isTokenCharacter(ch)) {
          return ChunkExtensionValue;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },
    ChunkExtensionValue {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '\r') {
          return ChunkExtensionCR;
        } else if (ch == ';') {
          return ChunkExtensionStart;
        } else if (isWhitespace(ch)) {
          return ChunkExtensionBWS;
        } else if (HTTPTools.isTokenCharacter(ch)) {
          return ChunkExtensionValue;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },
    /**
     * Inside a quoted-string extension value: {@code qdtext = HTAB / SP / %x21 / %x23-5B / %x5D-7E / obs-text}.
     */
    ChunkExtensionQuotedValue {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        int b = ch & 0xFF;
        if (b == '"') {
          return ChunkExtensionQuotedValueEnd;
        } else if (b == '\\') {
          return ChunkExtensionQuotedPair;
        } else if (b == '\t' || (b >= 0x20 && b != 0x7F)) {
          return ChunkExtensionQuotedValue;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },
    /**
     * The character after a backslash in a quoted-string: {@code quoted-pair = "\" ( HTAB / SP / VCHAR / obs-text )}.
     */
    ChunkExtensionQuotedPair {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        int b = ch & 0xFF;
        if (b == '\t' || (b >= 0x20 && b != 0x7F)) {
          return ChunkExtensionQuotedValue;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },
    ChunkExtensionQuotedValueEnd {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '\r') {
          return ChunkExtensionCR;
        } else if (ch == ';') {
          return ChunkExtensionStart;
        } else if (isWhitespace(ch)) {
          return ChunkExtensionBWS;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },
    ChunkExtensionCR {
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '\n') {
          return ChunkExtensionLF;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },
    ChunkExtensionLF {
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        return Chunk;
      }
    },
    ChunkSize {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '\r') {
          return ChunkSizeCR;
        } else if (ch == ';') {
          return ChunkExtensionStart;
        } else if (isWhitespace(ch)) {
          return ChunkExtensionBWS;
        } else if (HTTPTools.isHexadecimalCharacter(ch)) {
          return ChunkSize;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },

    ChunkSizeCR {
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '\n') {
          return ChunkSizeLF;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },

    ChunkSizeLF {
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        return Chunk;
      }
    },
    Chunk {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (length == 0) {
          // Following the final 0 length chunk, trailers are optional.
          if (HTTPTools.isURICharacter(ch)) {
            return Trailer;
          } else {
            return Complete;
          }

        } else if (bytesRead == length && ch == '\r') {
          return ChunkCR;
        } else if (bytesRead < length) {
          return Chunk;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },

    ChunkCR {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '\n') {
          return length == 0 ? Complete : ChunkLF;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },

    ChunkLF {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (length == 0) {
          return Complete;
        } else if (HTTPTools.isHexadecimalCharacter(ch)) {
          return ChunkSize;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },

    Complete {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        return Complete;
      }
    },
    Trailer {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '\r') {
          return TrailerCR;
        } else {
          return Trailer;
        }
      }
    },
    TrailerCR {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (ch == '\n') {
          return TrailerLF;
        }

        throw HTTPTools.makeParseException(ch, this);
      }
    },
    TrailerLF {
      @Override
      public ChunkedBodyState next(byte ch, long length, long bytesRead) {
        if (HTTPTools.isURICharacter(ch)) {
          return Trailer;
        } else {
          return Complete;
        }
      }
    };

    private static boolean isWhitespace(byte ch) {
      return ch == ' ' || ch == '\t';
    }

    public abstract ChunkedInputStream.ChunkedBodyState next(byte ch, long length, long bytesRead);
  }
}
