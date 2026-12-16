/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.fuzz;

import module java.base;

import org.lattejava.http.server.internal.h2.HTTP2FrameReader;

/**
 * Reads frames from the input until it ends, with the frame buffer sized to the default SETTINGS_MAX_FRAME_SIZE.
 */
public class HTTP2FrameReaderFuzzer {
  public static void fuzzerTestOneInput(byte[] data) {
    var reader = new HTTP2FrameReader(new ShortReadInputStream(data, 1 + data.length % 13), new byte[16384], 128 * 1024);
    try {
      while (true) {
        reader.readFrame();
      }
    } catch (IOException e) {
      // The end of the input, or a frame the connection answers with GOAWAY(FRAME_SIZE_ERROR), GOAWAY(PROTOCOL_ERROR)
      // or GOAWAY(ENHANCE_YOUR_CALM).
    }
  }
}
