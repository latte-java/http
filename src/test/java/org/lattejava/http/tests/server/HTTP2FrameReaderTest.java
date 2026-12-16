/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import org.lattejava.http.server.internal.h2.HTTP2Frame;
import org.lattejava.http.server.internal.h2.HTTP2FrameReader;
import org.lattejava.http.server.internal.h2.HTTP2FrameWriter;

import static org.testng.Assert.*;

public class HTTP2FrameReaderTest {
  private byte[] header(int length, int type, int flags, int streamId) {
    return new byte[]{
        (byte) ((length >> 16) & 0xFF), (byte) ((length >> 8) & 0xFF), (byte) (length & 0xFF),
        (byte) type, (byte) flags,
        (byte) ((streamId >> 24) & 0x7F), (byte) ((streamId >> 16) & 0xFF), (byte) ((streamId >> 8) & 0xFF), (byte) (streamId & 0xFF)
    };
  }

  @Test
  public void reads_data_frame() throws Exception {
    byte[] payload = "hello".getBytes();
    var bytes = new ByteArrayOutputStream();
    bytes.write(header(payload.length, 0x0, 0x1, 7));
    bytes.write(payload);

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(bytes.toByteArray()), new byte[16384], Integer.MAX_VALUE);
    HTTP2Frame frame = reader.readFrame();

    assertTrue(frame instanceof HTTP2Frame.DataFrame);
    var data = (HTTP2Frame.DataFrame) frame;
    assertEquals(data.streamId(), 7);
    assertEquals(data.flags(), 0x1);
    assertEquals(data.data(), payload);
  }

  @Test
  public void reads_frame_whose_header_arrives_in_pieces() throws Exception {
    // Use case: A frame whose header arrives split across reads is assembled whole, and the reader reports a frame in
    // progress from the first piece until the frame is complete.
    byte[] payload = "hello".getBytes();
    var bytes = new ByteArrayOutputStream();
    bytes.write(header(payload.length, 0x0, 0x1, 7));
    bytes.write(payload);

    // Hands out a few bytes per read and records whether a frame was in progress when each read began.
    var frameInProgress = new ArrayList<Boolean>();
    var holder = new AtomicReference<HTTP2FrameReader>();
    var source = new ByteArrayInputStream(bytes.toByteArray());
    var in = new InputStream() {
      @Override
      public int read() {
        frameInProgress.add(holder.get().frameStartInstant() != 0);
        return source.read();
      }

      @Override
      public int read(byte[] b, int off, int len) {
        frameInProgress.add(holder.get().frameStartInstant() != 0);
        return source.read(b, off, Math.min(len, 4));
      }
    };
    var reader = new HTTP2FrameReader(in, new byte[16384], Integer.MAX_VALUE);
    holder.set(reader);

    var frame = (HTTP2Frame.DataFrame) reader.readFrame();
    assertEquals(frame.streamId(), 7);
    assertEquals(frame.flags(), 0x1);
    assertEquals(frame.data(), payload);

    // No frame is in progress before the first byte, one is for every read after it, and none once the frame is read.
    assertFalse(frameInProgress.getFirst());
    assertTrue(frameInProgress.size() > 2);
    assertFalse(frameInProgress.subList(1, frameInProgress.size()).contains(false));
    assertEquals(reader.frameStartInstant(), 0);
  }

  @Test
  public void reads_settings_ack_with_empty_payload() throws Exception {
    var bytes = new ByteArrayOutputStream();
    bytes.write(header(0, 0x4, 0x1, 0));

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(bytes.toByteArray()), new byte[16384], Integer.MAX_VALUE);
    HTTP2Frame frame = reader.readFrame();

    assertTrue(frame instanceof HTTP2Frame.SettingsFrame);
    assertEquals(frame.flags(), 0x1);
  }

  @Test
  public void reads_window_update() throws Exception {
    var bytes = new ByteArrayOutputStream();
    bytes.write(header(4, 0x8, 0, 3));
    bytes.write(new byte[]{0, 0, 0, 100});

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(bytes.toByteArray()), new byte[16384], Integer.MAX_VALUE);
    HTTP2Frame frame = reader.readFrame();

    var wu = (HTTP2Frame.WindowUpdateFrame) frame;
    assertEquals(wu.streamId(), 3);
    assertEquals(wu.windowSizeIncrement(), 100);
  }

  @Test
  public void reads_unknown_frame_type() throws Exception {
    var bytes = new ByteArrayOutputStream();
    bytes.write(header(2, 0xFE, 0, 5));
    bytes.write(new byte[]{1, 2});

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(bytes.toByteArray()), new byte[16384], Integer.MAX_VALUE);
    HTTP2Frame frame = reader.readFrame();

    assertTrue(frame instanceof HTTP2Frame.UnknownFrame);
    var unk = (HTTP2Frame.UnknownFrame) frame;
    assertEquals(unk.type(), 0xFE);
  }

  @Test
  public void rst_stream_with_wrong_payload_length_throws() throws Exception {
    var bytes = new ByteArrayOutputStream();
    bytes.write(header(3, 0x3, 0, 1)); // RST_STREAM payload must be exactly 4
    bytes.write(new byte[]{1, 2, 3});

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(bytes.toByteArray()), new byte[16384], Integer.MAX_VALUE);
    expectThrows(HTTP2FrameReader.FrameSizeException.class, reader::readFrame);
  }

  @Test
  public void round_trip_data_frame() throws Exception {
    var sink = new ByteArrayOutputStream();
    var writer = new HTTP2FrameWriter(sink, new byte[16384 + 9]);
    writer.writeFrame(new HTTP2Frame.DataFrame(7, 0x1, "hello".getBytes()));

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(sink.toByteArray()), new byte[16384], Integer.MAX_VALUE);
    var frame = (HTTP2Frame.DataFrame) reader.readFrame();
    assertEquals(frame.streamId(), 7);
    assertEquals(frame.flags(), 0x1);
    assertEquals(frame.data(), "hello".getBytes());
  }

  @Test
  public void round_trip_goaway() throws Exception {
    var sink = new ByteArrayOutputStream();
    var writer = new HTTP2FrameWriter(sink, new byte[16384 + 9]);
    writer.writeFrame(new HTTP2Frame.GoawayFrame(13, 0x1, new byte[0]));

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(sink.toByteArray()), new byte[16384], Integer.MAX_VALUE);
    var frame = (HTTP2Frame.GoawayFrame) reader.readFrame();
    assertEquals(frame.lastStreamId(), 13);
    assertEquals(frame.errorCode(), 0x1);
  }

  @Test
  public void round_trip_ping() throws Exception {
    var sink = new ByteArrayOutputStream();
    var writer = new HTTP2FrameWriter(sink, new byte[16384 + 9]);
    byte[] opaque = {1, 2, 3, 4, 5, 6, 7, 8};
    writer.writeFrame(new HTTP2Frame.PingFrame(0, opaque));

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(sink.toByteArray()), new byte[16384], Integer.MAX_VALUE);
    var frame = (HTTP2Frame.PingFrame) reader.readFrame();
    assertEquals(frame.data(), opaque);
  }

  @Test
  public void round_trip_rst_stream() throws Exception {
    var sink = new ByteArrayOutputStream();
    var writer = new HTTP2FrameWriter(sink, new byte[16384 + 9]);
    writer.writeFrame(new HTTP2Frame.RSTStreamFrame(5, 0x3));

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(sink.toByteArray()), new byte[16384], Integer.MAX_VALUE);
    var frame = (HTTP2Frame.RSTStreamFrame) reader.readFrame();
    assertEquals(frame.streamId(), 5);
    assertEquals(frame.errorCode(), 0x3);
  }

  @Test
  public void round_trip_settings_with_payload() throws Exception {
    byte[] payload = {0, 1, 0, 0, 0x10, 0}; // HEADER_TABLE_SIZE = 4096
    var sink = new ByteArrayOutputStream();
    var writer = new HTTP2FrameWriter(sink, new byte[16384 + 9]);
    writer.writeFrame(new HTTP2Frame.SettingsFrame(0, payload));

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(sink.toByteArray()), new byte[16384], Integer.MAX_VALUE);
    var frame = (HTTP2Frame.SettingsFrame) reader.readFrame();
    assertEquals(frame.data(), payload);
  }

  @Test
  public void round_trip_window_update() throws Exception {
    var sink = new ByteArrayOutputStream();
    var writer = new HTTP2FrameWriter(sink, new byte[16384 + 9]);
    writer.writeFrame(new HTTP2Frame.WindowUpdateFrame(11, 1024));

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(sink.toByteArray()), new byte[16384], Integer.MAX_VALUE);
    var frame = (HTTP2Frame.WindowUpdateFrame) reader.readFrame();
    assertEquals(frame.streamId(), 11);
    assertEquals(frame.windowSizeIncrement(), 1024);
  }

  @Test(dataProvider = "continuationFrameLimits")
  public void header_block_is_held_to_the_continuation_frame_limit(int maxHeaderListSize, int limit) throws Exception {
    // Use case: A header block spread over as many CONTINUATION frames as its size limit allows is assembled, and one
    // frame more is rejected even though the frames are empty and add nothing to the block's size.
    byte[] fragment = {(byte) 0x82};

    // A block that ends on the last frame the limit allows is returned whole.
    var atLimit = new ByteArrayInputStream(headerBlock(fragment, limit));
    var reader = new HTTP2FrameReader(atLimit, new byte[16384], maxHeaderListSize);
    var frame = (HTTP2Frame.HeadersFrame) reader.readFrame();
    assertEquals(frame.streamId(), 1);
    assertEquals(frame.flags(), 0x4);
    assertEquals(frame.data(), fragment);

    // A block with one more frame fails at that frame.
    var pastLimit = new ByteArrayInputStream(headerBlock(fragment, limit + 1));
    var floodReader = new HTTP2FrameReader(pastLimit, new byte[16384], maxHeaderListSize);
    var e = expectThrows(HTTP2FrameReader.HeaderListSizeException.class, floodReader::readFrame);
    assertEquals(e.getMessage(), "Header block exceeds [" + limit + "] CONTINUATION frames");
  }

  @DataProvider
  public Object[][] continuationFrameLimits() {
    return new Object[][]{
        // The smallest size limit
        {1, 8},
        // One byte short of another full frame, and exactly one
        {16_383, 8},
        {16_384, 9},
        // The server's default request header size
        {128 * 1024, 16},
        // A raised size limit, and no size limit
        {1024 * 1024, 72},
        {Integer.MAX_VALUE, 131_079}
    };
  }

  @Test
  public void largest_header_block_in_full_frames_is_assembled() throws Exception {
    // Use case: A header block of exactly the size limit, sent in full frames of the smallest frame size a client can
    // be held to, is assembled whole and stays inside the CONTINUATION frame limit.
    int maxHeaderListSize = 128 * 1024;
    byte[] block = new byte[maxHeaderListSize];
    new Random(42).nextBytes(block);

    // One HEADERS frame and then CONTINUATION frames, every one of them full.
    var bytes = new ByteArrayOutputStream();
    for (int offset = 0; offset < block.length; offset += 16384) {
      boolean last = offset + 16384 == block.length;
      bytes.write(header(16384, offset == 0 ? 0x1 : 0x9, last ? 0x4 : 0x0, 1));
      bytes.write(block, offset, 16384);
    }

    var reader = new HTTP2FrameReader(new ByteArrayInputStream(bytes.toByteArray()), new byte[16384], maxHeaderListSize);
    var frame = (HTTP2Frame.HeadersFrame) reader.readFrame();
    assertEquals(frame.data(), block);
  }

  /**
   * Builds a header block on stream 1: a HEADERS frame carrying {@code fragment} without END_HEADERS, followed by
   * {@code continuationFrames} empty CONTINUATION frames, the last of which has END_HEADERS.
   */
  private byte[] headerBlock(byte[] fragment, int continuationFrames) throws IOException {
    var bytes = new ByteArrayOutputStream();
    bytes.write(header(fragment.length, 0x1, 0x0, 1));
    bytes.write(fragment);
    for (int i = 1; i <= continuationFrames; i++) {
      bytes.write(header(0, 0x9, i == continuationFrames ? 0x4 : 0x0, 1));
    }
    return bytes.toByteArray();
  }
}
