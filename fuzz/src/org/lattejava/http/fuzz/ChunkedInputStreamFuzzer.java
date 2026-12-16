/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.HTTPProcessingException;
import org.lattejava.http.ParseException;
import org.lattejava.http.io.ChunkException;
import org.lattejava.http.io.ChunkedInputStream;
import org.lattejava.http.io.PushbackInputStream;

/**
 * Reads the input as a chunked request body to its end, with the buffer and limits the server uses by default. The body
 * is read from one read with a large destination and from short reads with a small destination, and both must give the
 * same content, the same trailers and leave the same bytes for the next request.
 */
public class ChunkedInputStreamFuzzer {
  public static void fuzzerTestOneInput(byte[] data) {
    String whole = read(data, data.length, 8192);
    String split = read(data, 1 + data.length % 13, 1 + data.length % 7);
    if (!whole.equals(split)) {
      throw new IllegalStateException("One read gave [" + whole + "] and short reads gave [" + split + "]");
    }
  }

  private static String read(byte[] data, int readSize, int destinationSize) {
    var delegate = new PushbackInputStream(new ShortReadInputStream(data, readSize), null);
    var chunked = new ChunkedInputStream(delegate, 4 * 1024, 1024 * 1024, 128 * 1024);
    var body = new ByteArrayOutputStream();
    byte[] destination = new byte[destinationSize];
    try {
      int read;
      while ((read = chunked.read(destination, 0, destination.length)) != -1) {
        body.write(destination, 0, read);
      }

      // The content can't be larger than the chunked encoding of it
      if (body.size() > data.length) {
        throw new IllegalStateException("Read [" + body.size() + "] bytes of content from [" + data.length + "] bytes of input");
      }

      return HexFormat.of().formatHex(body.toByteArray()) + " " + chunked.getTrailers() + " " + HexFormat.of().formatHex(delegate.readAllBytes());
    } catch (ChunkException e) {
      // An invalid chunk size. Caught on its own so that this compiles whichever exception it extends.
      return e.getClass().getName();
    } catch (ParseException e) {
      // Caught on its own so that this compiles whichever exception it extends.
      return e.getClass().getName();
    } catch (HTTPProcessingException e) {
      // An invalid or oversized chunked body. The connection answers with the exception's status (400 for a
      // ParseException) or closes.
      return e.getClass().getName();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
