/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import java.time.Duration;
import java.util.concurrent.TimeoutException;
import java.util.function.Predicate;

import org.lattejava.http.server.internal.h2.HPACKDecoder;
import org.lattejava.http.server.internal.h2.HPACKDynamicTable;
import org.lattejava.http.server.internal.h2.HPACKEncoder;
import org.lattejava.http.server.internal.h2.HTTP2Frame;
import org.lattejava.http.server.internal.h2.HTTP2OutputProtocol;
import org.lattejava.http.server.internal.h2.HTTP2Settings;
import org.lattejava.http.server.internal.h2.HTTP2Stream;
import org.lattejava.http.server.internal.h2.HTTP2StreamRegistry;
import org.lattejava.http.server.internal.h2.HTTP2Window;
import org.lattejava.http.server.internal.h2.HTTP2WriterThread;

import static org.testng.Assert.*;

/**
 * Tests for a response header block that has to wait for room in the connection's writer queue. A client that reads
 * slower than a handler writes leaves the queue full, and a handler on another stream that then sends its response
 * headers or trailers waits for room. That wait must not hold up the other streams of the connection or the other
 * connections of the server, and it must not change what reaches the client or in which order.
 *
 * <p>The tests with a real client fill the queue with many endless responses instead of one. A response the transport
 * has stopped can still move a little when the client sends something, and the writer then takes a batch of frames off
 * the queue. With more handlers waiting for room than two batches hold, all of them ahead of the header block, that
 * room goes to them and the header block keeps waiting.
 */
public class HTTP2HeaderCommitBackpressureTest extends BaseHTTP2RawTest {
  private static final List<String> EMPTY_RESPONSE = List.of("HEADERS :status=200", "DATA 0 END_STREAM");

  // More than twice HTTP2WriterThread.BATCH_SIZE, the frames the writer takes off its queue at a time.
  private static final int FLOODS = 70;

  // The first stream sends the header block that waits, and the endless responses are on the streams after it.
  private static final int LAST_FLOOD_STREAM = 1 + 2 * FLOODS;

  private static final int NEXT_STREAM = LAST_FLOOD_STREAM + 2;

  private static final List<String> RESPONSE_WITH_TRAILERS = List.of("HEADERS :status=200", "DATA 1",
      "HEADERS x-checksum=abc END_STREAM");

  @DataProvider
  public Object[][] headerBlocks() {
    // Whether the header block is the trailers.
    return new Object[][]{
        {false},
        {true}
    };
  }

  @Test(dataProvider = "headerBlocks")
  public void header_block_is_not_queued_after_server_reset(boolean trailers) throws Exception {
    // Use case: Once the server has reset a stream, a header block the handler sends on it is neither encoded nor
    // queued, so no header block follows the RST_STREAM and the header compression state stays in step with the
    // client's.
    // Spec: RFC 9113 §5.1.
    var queued = new QueuedStream(trailers);
    queued.stream.reset();

    Thread sender = queued.send();
    assertTrue(sender.join(Duration.ofSeconds(5)), "The handler never returned from sending the header block");

    assertTrue(queued.queue.isEmpty());
    assertEquals(queued.table.entryCount(), 0);
    assertFalse(queued.protocol.wroteToClient());
  }

  @Test(dataProvider = "headerBlocks")
  public void header_block_is_not_sent_after_server_reset(boolean trailers) throws Exception {
    // Use case: A response whose stream the server reset before the handler sent its headers or trailers sends no
    // header block after the RST_STREAM.
    // Spec: RFC 9113 §5.1.
    var handler = new BackedUpHandler(trailers);
    handler.finish.countDown();
    try (var server = startServer(handler);
         var sock = openH2CConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var in = sock.getInputStream();
      var out = sock.getOutputStream();

      // The handler holds its response. In the trailers case the headers and the body are already sent.
      writeRequest(out, 1, "/commit", true);
      out.flush();
      assertTrue(handler.ready.await(30, TimeUnit.SECONDS), "The handler never ran");

      // The server resets the stream before the handler goes on.
      var log = new FrameLog();
      writeEmptyWindowUpdate(out, 1);
      assertTrue(log.readUntil(in, l -> l.on(1).contains("RST_STREAM 1")), "The connection ended without a RST_STREAM");

      // The handler sends its header block and finishes. A PING after that shows what the stream got in the end.
      handler.release.countDown();
      assertTrue(handler.committer.get().join(Duration.ofSeconds(10)), "The handler never finished");
      writePing(out);
      assertTrue(log.readUntil(in, l -> l.pingAcked), "The connection ended without a PING ACK");
      assertEquals(log.on(1), trailers
          ? List.of("HEADERS :status=200", "DATA 1", "RST_STREAM 1")
          : List.of("RST_STREAM 1"));
    }
  }

  @Test(dataProvider = "headerBlocks", groups = "timeouts")
  public void header_block_that_outwaits_writer_queue_is_dropped(boolean trailers) throws Exception {
    // Use case: A header block that finds no room in the writer queue for as long as the writer allows is dropped and
    // the connection ends. Requests on the connection's other streams are still handled during that wait, and the
    // server serves new connections after it.
    var handler = new BackedUpHandler(trailers);
    handler.finish.countDown();
    try (var server = startServer(handler);
         var sock = openUnreadConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();

      // Fill the writer queue, then have the first stream send the header block that has to wait for room.
      fillWriterQueue(out, handler, true);
      long start = System.nanoTime();
      commitHeaderBlock(handler);

      // Requests on other streams are handled during the wait.
      writeRequest(out, NEXT_STREAM, "/probe", true);
      writeRequest(out, NEXT_STREAM + 2, "/probe", true);
      out.flush();
      assertProbesHandled(handler);

      // The wait runs to the writer's limit and no further, and the handler finishes.
      assertTrue(handler.committer.get().join(Duration.ofSeconds(10)), "The handler never finished");
      long waited = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
      assertTrue(waited >= 5_000 && waited < 8_000, "The header block waited [" + waited + "] ms");

      // The next frame from the client wakes the reader, which ends the connection. The dropped block never arrives.
      writePing(out);
      var log = new FrameLog();
      assertFalse(log.readUntil(sock.getInputStream(), l -> false));
      assertEquals(log.on(1), trailers ? List.of("HEADERS :status=200", "DATA 1") : List.of());

      // The server still serves a new connection.
      try (var fresh = openH2CConnection(server.getActualPort())) {
        fresh.setSoTimeout(10_000);
        assertPingAcked(fresh);
      }
    }
  }

  @Test(dataProvider = "headerBlocks")
  public void header_blocks_queued_behind_waiting_one_do_not_stall_other_streams(boolean trailers) throws Exception {
    // Use case: Responses that send their headers while another stream's header block waits for room queue up behind
    // it. The server still handles what the client sends meanwhile, a reset of one of the queued streams included, and
    // once the client reads again every response arrives whole. The reset stream gets only the header block that was
    // already on its way.
    var handler = new BackedUpHandler(trailers);
    handler.finish.countDown();
    try (var server = startServer(handler);
         var sock = openUnreadConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var in = sock.getInputStream();
      var out = sock.getOutputStream();

      // Fill the writer queue, then have the first stream send the header block that has to wait for room.
      fillWriterQueue(out, handler, true);
      commitHeaderBlock(handler);

      // More responses send their headers, and each waits its turn behind the first.
      writeRequest(out, NEXT_STREAM, "/queued", true);
      writeRequest(out, NEXT_STREAM + 2, "/queued", true);
      out.flush();
      assertTrue(handler.queuedStarted.await(2, TimeUnit.SECONDS),
          "The requests behind the waiting stream never reached the handler");
      for (Thread thread : handler.queued) {
        awaitState(thread, Thread.State.BLOCKED);
      }

      // The client resets one of the queued streams and sends more requests.
      writeFrameHeader(out, 4, 0x3 /* RST_STREAM */, 0, NEXT_STREAM);
      out.write(new byte[]{0, 0, 0, 0x8 /* CANCEL */});
      writeRequest(out, NEXT_STREAM + 4, "/probe", true);
      writeRequest(out, NEXT_STREAM + 6, "/probe", true);
      out.flush();
      assertProbesHandled(handler);
      for (Thread thread : handler.queued) {
        assertEquals(thread.getState(), Thread.State.BLOCKED);
      }

      // The client reads again until every response has arrived and the queued handlers have finished.
      var log = new FrameLog();
      Predicate<FrameLog> complete = l -> l.ended(1) && !l.on(NEXT_STREAM).isEmpty() && l.ended(NEXT_STREAM + 2)
          && l.ended(NEXT_STREAM + 4) && l.ended(NEXT_STREAM + 6) && handler.queued.stream().noneMatch(Thread::isAlive);
      assertTrue(log.readUntil(in, complete), "The connection ended before the responses were complete");

      // A PING after that shows what the reset stream got in the end.
      writePing(out);
      assertTrue(log.readUntil(in, l -> l.pingAcked), "The connection ended without a PING ACK");
      assertEquals(log.on(1), trailers ? RESPONSE_WITH_TRAILERS : EMPTY_RESPONSE);
      assertEquals(log.on(NEXT_STREAM), List.of("HEADERS :status=200"));
      assertEquals(log.on(NEXT_STREAM + 2), EMPTY_RESPONSE);
      assertEquals(log.on(NEXT_STREAM + 4), EMPTY_RESPONSE);
      assertEquals(log.on(NEXT_STREAM + 6), EMPTY_RESPONSE);
    }
  }

  @DataProvider
  public Object[][] readerSteps() {
    // What the reader thread and the reaper do with a stream that is live.
    Map<String, Consumer<QueuedStream>> steps = new LinkedHashMap<>();
    steps.put("read the state", queued -> queued.stream.state());
    steps.put("look for an open request", queued -> queued.registry.anyRequestSideOpen());
    steps.put("look for a pending response", queued -> queued.registry.anyResponsePending());
    steps.put("count body bytes", queued -> queued.stream.incrementDataCount(1));
    steps.put("check the body length", queued -> queued.stream.dataLengthMatches());
    steps.put("apply a DATA frame", queued -> queued.stream.applyEvent(HTTP2Stream.Event.RECV_DATA_NO_END_STREAM));
    steps.put("apply the end of the request",
        queued -> queued.stream.applyEvent(HTTP2Stream.Event.RECV_DATA_END_STREAM));
    steps.put("apply the client's reset", queued -> {
      queued.stream.applyEvent(HTTP2Stream.Event.RECV_RST_STREAM);
      queued.stream.close();
    });

    // Each step runs against waiting headers and against waiting trailers.
    return steps.entrySet()
                .stream()
                .flatMap(step -> Stream.of(false, true)
                                       .map(trailers -> new Object[]{step.getKey(), step.getValue(), trailers}))
                .toArray(Object[][]::new);
  }

  @Test(dataProvider = "headerBlocks")
  public void server_reset_follows_waiting_header_block(boolean trailers) throws Exception {
    // Use case: A stream the server resets while its response header block waits for room still gets that block, then
    // the RST_STREAM, and no header block or data after it.
    // Spec: RFC 9113 §5.1.
    var handler = new BackedUpHandler(trailers);
    try (var server = startServer(handler);
         var sock = openUnreadConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var in = sock.getInputStream();
      var out = sock.getOutputStream();

      // The first stream's request stays open so the server can still reset it, and its header block waits for room.
      fillWriterQueue(out, handler, false);
      commitHeaderBlock(handler);

      // The server resets the waiting stream. The pause lets the reader reach the reset while the block still waits.
      writeEmptyWindowUpdate(out, 1);
      Thread.sleep(500);
      assertStillWaiting(handler);

      // The client reads again, which makes room in the writer queue.
      var log = new FrameLog();
      assertTrue(log.readUntil(in, l -> l.on(1).contains("RST_STREAM 1")), "The connection ended without a RST_STREAM");

      // The handler finishes while the client keeps reading, and a PING shows what the stream got in the end.
      handler.finish.countDown();
      assertTrue(log.readUntil(in, l -> !handler.committer.get().isAlive()),
          "The connection ended with the handler still running");
      writePing(out);
      assertTrue(log.readUntil(in, l -> l.pingAcked), "The connection ended without a PING ACK");
      List<String> frames = log.on(1);
      if (trailers) {
        // The finished response with the request still open may add a RST_STREAM of its own, before or after.
        assertEquals(frames.subList(0, RESPONSE_WITH_TRAILERS.size()), RESPONSE_WITH_TRAILERS);
        List<String> rest = frames.subList(RESPONSE_WITH_TRAILERS.size(), frames.size());
        assertTrue(rest.contains("RST_STREAM 1"), rest.toString());
        assertTrue(Set.of("RST_STREAM 0", "RST_STREAM 1").containsAll(rest), rest.toString());
      } else {
        assertEquals(frames, List.of("HEADERS :status=200", "RST_STREAM 1"));
      }
    }
  }

  @Test(dataProvider = "headerBlocks")
  public void server_reset_waits_for_waiting_header_block(boolean trailers) throws Exception {
    // Use case: A reset of a stream by the server that comes while the stream's header block waits for room does not
    // close the stream until the block is in the writer queue, so the RST_STREAM that follows the reset can't get
    // ahead of the block.
    // Spec: RFC 9113 §5.1.
    var queued = new QueuedStream(trailers);
    var filler = new HTTP2Frame.PingFrame(0, new byte[8]);
    queued.queue.add(filler);
    Thread sender = queued.send();
    awaitState(sender, Thread.State.TIMED_WAITING);

    // The reset has to wait, and the stream stays as the header block left it.
    Thread resetter = Thread.ofVirtual().start(queued.stream::reset);
    awaitState(resetter, Thread.State.BLOCKED);
    assertEquals(queued.stream.state(), trailers ? HTTP2Stream.State.HALF_CLOSED_LOCAL : HTTP2Stream.State.OPEN);

    // Room in the queue lets the header block in, and only then does the reset go through.
    assertSame(queued.queue.take(), filler);
    assertTrue(sender.join(Duration.ofSeconds(5)), "The handler never returned from sending the header block");
    assertTrue(resetter.join(Duration.ofSeconds(5)), "The reset never returned");

    var frame = (HTTP2Frame.HeadersFrame) queued.queue.poll();
    assertNotNull(frame, "The header block was not queued");
    assertEquals(frame.streamId(), 1);
    assertEquals(frame.flags(),
        trailers ? HTTP2Frame.FLAG_END_HEADERS | HTTP2Frame.FLAG_END_STREAM : HTTP2Frame.FLAG_END_HEADERS);
    assertEquals(queued.table.entryCount(), 1);
    assertEquals(queued.stream.state(), HTTP2Stream.State.CLOSED);
    assertTrue(queued.registry.consumeReset(1));
  }

  @DataProvider
  public Object[][] waitingHeaderBlocks() {
    // Whether the header block is the trailers, and the frame the client sends on the waiting stream during the wait.
    // Trailers after a request that has ended close the stream, so there is no row for a reset of that stream.
    return new Object[][]{
        {false, ClientFrame.NONE},
        {false, ClientFrame.RST_STREAM_AFTER_REQUEST},
        {false, ClientFrame.DATA},
        {false, ClientFrame.END_STREAM},
        {false, ClientFrame.TRAILERS},
        {false, ClientFrame.RST_STREAM},
        {true, ClientFrame.NONE},
        {true, ClientFrame.DATA},
        {true, ClientFrame.END_STREAM},
        {true, ClientFrame.TRAILERS},
        {true, ClientFrame.RST_STREAM}
    };
  }

  @Test(dataProvider = "headerBlocks")
  public void waiting_header_block_arrives_in_order_when_client_reads_again(boolean trailers) throws Exception {
    // Use case: When a client that stopped reading reads again, the response whose header block waited for room and
    // the responses of the requests handled during that wait all arrive whole, each with its headers ahead of its body.
    var handler = new BackedUpHandler(trailers);
    handler.finish.countDown();
    try (var server = startServer(handler);
         var sock = openUnreadConnection(server.getActualPort())) {
      sock.setSoTimeout(10_000);
      var out = sock.getOutputStream();

      // Fill the writer queue, then have the first stream send the header block that has to wait for room.
      fillWriterQueue(out, handler, true);
      commitHeaderBlock(handler);

      // More requests are handled during the wait, and their responses queue up behind the waiting header block.
      writeRequest(out, NEXT_STREAM, "/probe", true);
      writeRequest(out, NEXT_STREAM + 2, "/probe", true);
      out.flush();
      assertProbesHandled(handler);

      // The client reads again, which makes room in the writer queue.
      var log = new FrameLog();
      Predicate<FrameLog> complete = l -> l.ended(1) && l.ended(NEXT_STREAM) && l.ended(NEXT_STREAM + 2);
      assertTrue(log.readUntil(sock.getInputStream(), complete),
          "The connection ended before the responses were complete");
      assertEquals(log.on(1), trailers ? RESPONSE_WITH_TRAILERS : EMPTY_RESPONSE);
      assertEquals(log.on(NEXT_STREAM), EMPTY_RESPONSE);
      assertEquals(log.on(NEXT_STREAM + 2), EMPTY_RESPONSE);
    }
  }

  @Test(groups = "timeouts")
  public void waiting_header_block_does_not_delay_eviction_of_other_connections() throws Exception {
    // Use case: A connection whose response header block is waiting on a full writer queue doesn't hold up the reaper.
    // Another connection that reaches the maximum connection age during that wait is still evicted on schedule.
    var handler = new BackedUpHandler(false);
    Duration maxAge = Duration.ofSeconds(5);
    // The throughput check is off so the reaper doesn't evict the backed-up connection for its stalled response.
    var server = makeServer("http", handler, sniffListener()).withMaxConnectionAgeDuration(maxAge)
                                                             .withMinimumWriteThroughput(-1)
                                                             .withShutdownDuration(Duration.ofSeconds(2))
                                                             .start();
    // The backed-up connection is opened first, so the reaper checks it before the other one on every pass.
    try (var backedUp = openUnreadConnection(server.getActualPort());
         var other = openH2CConnection(server.getActualPort())) {
      long comesOfAge = System.currentTimeMillis() + maxAge.toMillis();
      other.setSoTimeout(20_000);

      // Fill the writer queue, then start the header block's wait shortly before the other connection comes of age.
      fillWriterQueue(backedUp.getOutputStream(), handler, true);
      long untilCommit = comesOfAge - 500 - System.currentTimeMillis();
      assertTrue(untilCommit > 0, "Filling the writer queue took too long to start the wait on time");
      Thread.sleep(untilCommit);
      commitHeaderBlock(handler);
      assertTrue(System.currentTimeMillis() < comesOfAge, "The wait started after the other connection came of age");

      // The eviction follows within one pass of the reaper, plus some slack.
      assertEquals(readGoaway(other.getInputStream()), new int[]{0, 0x0 /* NO_ERROR */});
      long late = System.currentTimeMillis() - comesOfAge;
      assertTrue(late < 3_250, "The connection was evicted [" + late + "] ms after it reached the maximum age");
    } finally {
      server.close();
    }
  }

  @Test(dataProvider = "waitingHeaderBlocks")
  public void waiting_header_block_does_not_stall_other_streams(boolean trailers, ClientFrame clientFrame)
      throws Exception {
    // Use case: While a response's headers or trailers wait for room in a writer queue that a client which stopped
    // reading has filled, the server keeps handling what the client sends: a frame on the waiting stream itself, and
    // requests on other streams, which reach their handlers without delay.
    var handler = new BackedUpHandler(trailers);
    try (var server = startServer(handler);
         var sock = openUnreadConnection(server.getActualPort())) {
      // Fill the writer queue, then have the first stream send the header block that has to wait for room.
      var out = sock.getOutputStream();
      fillWriterQueue(out, handler, clientFrame.requestEnded);
      commitHeaderBlock(handler);

      // The client's frame on the waiting stream arrives during the wait, and more requests behind it.
      writeOnWaitingStream(out, clientFrame);
      writeRequest(out, NEXT_STREAM, "/probe", true);
      writeRequest(out, NEXT_STREAM + 2, "/probe", true);
      out.flush();
      assertProbesHandled(handler);
    }
  }

  @Test(dataProvider = "readerSteps")
  public void waiting_header_block_leaves_stream_to_reader(String step, Consumer<QueuedStream> action, boolean trailers)
      throws Exception {
    // Use case: While a response header block waits for room in a full writer queue, the reader thread and the reaper
    // can still read and change the state of its stream, so a frame from the client and the checks of every other
    // connection aren't held up by the wait.
    var queued = new QueuedStream(trailers);
    queued.queue.add(new HTTP2Frame.PingFrame(0, new byte[8]));
    Thread sender = queued.send();
    try {
      awaitState(sender, Thread.State.TIMED_WAITING);

      // The step returns without waiting for the header block, and a step that throws fails the test.
      var reader = new FutureTask<Void>(() -> action.accept(queued), null);
      Thread.ofVirtual().start(reader);
      try {
        reader.get(2, TimeUnit.SECONDS);
      } catch (TimeoutException e) {
        fail("The reader could not [" + step + "] while the header block waited");
      }
      assertEquals(sender.getState(), Thread.State.TIMED_WAITING);
    } finally {
      // Room in the queue ends the wait.
      queued.queue.clear();
      sender.join();
    }
  }

  /**
   * Asserts that the probe requests reach their handler while the header block is still waiting, which shows that the
   * reader thread went on to the frames behind the ones of the waiting stream.
   */
  private void assertProbesHandled(BackedUpHandler handler) throws Exception {
    long start = System.nanoTime();
    boolean handled = handler.probes.await(2, TimeUnit.SECONDS);
    long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    assertTrue(handled,
        "After [" + millis + "] ms, [" + handler.probes.getCount() + "] of the requests had not reached the handler");

    // The header block is still in its wait for room, so the requests didn't get through because that wait ended.
    assertStillWaiting(handler);
  }

  /**
   * Asserts that the header block is still in its wait for room in the writer queue. The handler's thread has to be
   * inside the send of the header block, because a frame the response sends after it can wait for room in the same
   * way. The message tells a wait that the server ended from one that ended because the transport took more of the
   * endless responses and so made room.
   */
  private void assertStillWaiting(BackedUpHandler handler) {
    Thread committer = handler.committer.get();
    String send = handler.trailers ? "commitTrailers" : "commitHeaders";
    StackTraceElement[] stack = committer.getStackTrace();
    boolean sending = Arrays.stream(stack)
                            .anyMatch(frame -> frame.getClassName().equals(HTTP2OutputProtocol.class.getName())
                                && frame.getMethodName().equals(send));
    long moved = handler.written.get() - handler.writtenWhenStalled;
    String message = "The header block is no longer waiting for room. The endless responses wrote [" + moved
        + "] bytes more after they had stalled, and the handler's thread is at " + Arrays.toString(stack);
    assertTrue(sending, message);
    assertEquals(committer.getState(), Thread.State.TIMED_WAITING, message);
  }

  /**
   * Releases the first stream's handler, whose response then sends the header block that has to wait for room in the
   * full writer queue, and returns once the handler's thread is in that wait.
   */
  private void commitHeaderBlock(BackedUpHandler handler) throws Exception {
    handler.release.countDown();
    assertTrue(handler.committing.await(30, TimeUnit.SECONDS), "The handler was never released");

    // The wait for room has a time limit, and so can the wait of a later frame, so the send itself is checked too.
    awaitState(handler.committer.get(), Thread.State.TIMED_WAITING);
    assertStillWaiting(handler);
  }

  /**
   * Opens the stream whose header block will wait and holds its handler, then fills the socket buffers and the writer
   * queue with endless responses on other streams that the client doesn't read.
   */
  private void fillWriterQueue(OutputStream out, BackedUpHandler handler, boolean requestEnded) throws Exception {
    // The first stream goes as far as it can while the queue still has room.
    writeRequest(out, 1, "/commit", requestEnded);
    out.flush();
    assertTrue(handler.ready.await(30, TimeUnit.SECONDS), "The handler of the first stream never ran");

    // The endless responses send their headers while the queue still has room for all of them, and only then start
    // to write.
    for (int streamId = 3; streamId <= LAST_FLOOD_STREAM; streamId += 2) {
      writeRequest(out, streamId, "/flood", true);
    }
    out.flush();
    assertTrue(handler.floodsReady.await(30, TimeUnit.SECONDS), "The endless responses never sent their headers");
    handler.floodGate.countDown();

    // Every one of their handlers ends up waiting for room.
    awaitStalled(() -> handler.flooders.size() == FLOODS
        && handler.flooders.stream().allMatch(thread -> thread.getState() == Thread.State.WAITING), handler.written);
    handler.writtenWhenStalled = handler.written.get();
  }

  /**
   * Starts a server whose reaper doesn't evict a connection for a response that the client isn't reading, or for a
   * request that the client leaves open and sends nothing more of while the test goes on.
   */
  private HTTPServer startServer(HTTPHandler handler) {
    return makeServer("http", handler, sniffListener()).withMinimumReadThroughput(-1)
                                                       .withMinimumWriteThroughput(-1)
                                                       .withShutdownDuration(Duration.ofSeconds(2))
                                                       .start();
  }

  /** Writes a WINDOW_UPDATE that adds nothing, which is a stream error that makes the server reset the stream. */
  private void writeEmptyWindowUpdate(OutputStream out, int streamId) throws Exception {
    writeFrameHeader(out, 4, 0x8 /* WINDOW_UPDATE */, 0, streamId);
    out.write(new byte[4]);
    out.flush();
  }

  /** Writes the frame the client sends on the first stream while that stream's header block waits. */
  private void writeOnWaitingStream(OutputStream out, ClientFrame clientFrame) throws Exception {
    switch (clientFrame) {
      case DATA -> {
        writeFrameHeader(out, 1, 0x0 /* DATA */, 0, 1);
        out.write('a');
      }
      case END_STREAM -> writeFrameHeader(out, 0, 0x0 /* DATA */, 0x1 /* END_STREAM */, 1);
      case NONE -> {
      }
      case RST_STREAM, RST_STREAM_AFTER_REQUEST -> {
        writeFrameHeader(out, 4, 0x3 /* RST_STREAM */, 0, 1);
        out.write(new byte[]{0, 0, 0, 0x8 /* CANCEL */});
      }
      case TRAILERS -> {
        byte[] block = new HPACKEncoder(new HPACKDynamicTable(4096)).encode(List.of(
            new HPACKDynamicTable.HeaderField("x-request-checksum", "abc")));
        writeFrameHeader(out, block.length, 0x1 /* HEADERS */, 0x4 | 0x1 /* END_HEADERS | END_STREAM */, 1);
        out.write(block);
      }
    }
  }

  private void writePing(OutputStream out) throws Exception {
    writeFrameHeader(out, 8, 0x6 /* PING */, 0, 0);
    out.write(new byte[8]);
    out.flush();
  }

  /**
   * Writes a request for {@code path} as one HEADERS frame: a GET that ends the stream, or a POST whose body is still
   * to come.
   */
  private void writeRequest(OutputStream out, int streamId, String path, boolean endStream) throws Exception {
    byte[] block = new HPACKEncoder(new HPACKDynamicTable(4096)).encode(List.of(
        new HPACKDynamicTable.HeaderField(":method", endStream ? "GET" : "POST"),
        new HPACKDynamicTable.HeaderField(":path", path),
        new HPACKDynamicTable.HeaderField(":scheme", "http"),
        new HPACKDynamicTable.HeaderField(":authority", "localhost")));
    int flags = endStream ? 0x4 | 0x1 /* END_HEADERS | END_STREAM */ : 0x4 /* END_HEADERS */;
    writeFrameHeader(out, block.length, 0x1 /* HEADERS */, flags, streamId);
    out.write(block);
  }

  /** The frame the client sends on the waiting stream while that stream's header block waits. */
  public enum ClientFrame {
    DATA(false),
    END_STREAM(false),
    NONE(true),
    RST_STREAM(false),
    RST_STREAM_AFTER_REQUEST(true),
    TRAILERS(false);

    /** Whether the request ended with its HEADERS frame, before the wait. Otherwise its body is still open. */
    final boolean requestEnded;

    ClientFrame(boolean requestEnded) {
      this.requestEnded = requestEnded;
    }
  }

  /**
   * Serves the kinds of request these tests send: one whose response is held until the test releases it and then sends
   * a single header block, ones whose responses never end, ones that send their headers at once, and probes that only
   * record that they were handled.
   */
  private static class BackedUpHandler implements HTTPHandler {
    final AtomicReference<Thread> committer = new AtomicReference<>();
    final CountDownLatch committing = new CountDownLatch(1);
    final CountDownLatch finish = new CountDownLatch(1);
    final CountDownLatch floodGate = new CountDownLatch(1);
    final Queue<Thread> flooders = new ConcurrentLinkedQueue<>();
    final CountDownLatch floodsReady = new CountDownLatch(FLOODS);
    final CountDownLatch probes = new CountDownLatch(2);
    final Queue<Thread> queued = new ConcurrentLinkedQueue<>();
    final CountDownLatch queuedStarted = new CountDownLatch(2);
    final CountDownLatch ready = new CountDownLatch(1);
    final CountDownLatch release = new CountDownLatch(1);
    final boolean trailers;
    final AtomicLong written = new AtomicLong();
    volatile long writtenWhenStalled;

    BackedUpHandler(boolean trailers) {
      this.trailers = trailers;
    }

    @Override
    public void handle(HTTPRequest request, HTTPResponse response) throws Exception {
      response.setStatus(200);
      switch (request.getPath()) {
        case "/commit" -> {
          committer.set(Thread.currentThread());
          if (trailers) {
            // Send the headers and the body now, so that the trailers are all that is left when the handler returns.
            response.setTrailer("x-checksum", "abc");
            var os = response.getOutputStream();
            os.write('a');
            os.flush();
          }

          ready.countDown();
          release.await();
          committing.countDown();
          if (!trailers) {
            // Send the headers alone, and leave the end of the response until the test lets the handler finish.
            response.flush();
            finish.await();
          }
        }
        case "/flood" -> {
          response.flush();
          flooders.add(Thread.currentThread());
          floodsReady.countDown();
          floodGate.await();

          // A write that waits for room ends when the connection does. The check ends one that doesn't wait.
          var os = response.getOutputStream();
          byte[] chunk = new byte[16_384];
          while (!Thread.currentThread().isInterrupted()) {
            os.write(chunk);
            os.flush();
            written.addAndGet(chunk.length);
          }
        }
        case "/queued" -> {
          queued.add(Thread.currentThread());
          queuedStarted.countDown();
          response.flush();
        }
        default -> probes.countDown();
      }
    }
  }

  /**
   * Reads the frames the server sent and keeps a readable form of each, by stream and in the order they arrived. Header
   * blocks are decoded in that order too, as a client does. The frames of the endless responses aren't kept.
   */
  private static class FrameLog {
    final HPACKDecoder decoder = new HPACKDecoder(new HPACKDynamicTable(4096));
    final Map<Integer, List<String>> frames = new HashMap<>();
    boolean pingAcked;

    /** @return True when the stream's END_STREAM has arrived. */
    boolean ended(int streamId) {
      return on(streamId).stream().anyMatch(frame -> frame.endsWith(" END_STREAM"));
    }

    /** @return The frames that arrived on the stream so far. */
    List<String> on(int streamId) {
      return frames.getOrDefault(streamId, List.of());
    }

    /**
     * Reads frames until {@code done} accepts what has arrived.
     *
     * @return False when the connection ended first.
     */
    boolean readUntil(InputStream in, Predicate<FrameLog> done) throws IOException {
      while (!done.test(this)) {
        byte[] header;
        byte[] payload;
        try {
          header = in.readNBytes(9);
          if (header.length < 9) {
            return false;
          }

          int length = ((header[0] & 0xFF) << 16) | ((header[1] & 0xFF) << 8) | (header[2] & 0xFF);
          payload = in.readNBytes(length);
          if (payload.length < length) {
            return false;
          }
        } catch (SocketException e) {
          return false;
        }

        int type = header[3] & 0xFF;
        int streamId = ByteBuffer.wrap(header, 5, 4).getInt() & 0x7FFFFFFF;
        String endStream = (header[4] & 0x1) != 0 ? " END_STREAM" : "";
        String frame = switch (type) {
          case 0x0 -> "DATA " + payload.length + endStream;
          case 0x1 -> {
            var field = decoder.decode(payload).getFirst();
            yield "HEADERS " + field.name() + "=" + field.value() + endStream;
          }
          case 0x3 -> "RST_STREAM " + ByteBuffer.wrap(payload).getInt();
          default -> "FRAME " + type;
        };
        if (type == 0x6 && (header[4] & 0x1) != 0) {
          pingAcked = true;
        }
        if (streamId <= 1 || streamId > LAST_FLOOD_STREAM) {
          frames.computeIfAbsent(streamId, key -> new ArrayList<>()).add(frame);
        }
      }
      return true;
    }
  }

  /**
   * A stream whose response goes to a writer queue that the test fills and empties itself, with no socket and no
   * writer thread. The request is still open, so every frame a client may send on the stream is legal.
   */
  private static class QueuedStream {
    final HTTP2OutputProtocol protocol;
    final BlockingQueue<HTTP2Frame> queue = new ArrayBlockingQueue<>(1);
    final HTTP2StreamRegistry registry = new HTTP2StreamRegistry(HTTP2Settings.defaults(), HTTP2Settings.defaults(),
        null);
    final HTTPResponse response = new HTTPResponse();
    final HTTP2Stream stream = new HTTP2Stream(1, HTTP2Stream.State.OPEN, false, 65_535, 65_535, null, registry);
    final HPACKDynamicTable table = new HPACKDynamicTable(4096);
    final boolean trailers;

    QueuedStream(boolean trailers) {
      this.trailers = trailers;
      assertTrue(stream.open());
      response.setStatus(200);
      response.setHeader("x-request-id", "abc");
      response.setTrailer("x-checksum", "abc");
      protocol = new HTTP2OutputProtocol(response, stream, new HPACKEncoder(table), HTTP2WriterThread.forQueue(queue),
          new HTTP2Window(65_535), HTTP2Settings.defaults(), new Throughput(0, 0));
    }

    /** Sends the response's headers or its trailers from a new thread, as a handler does. */
    Thread send() {
      return Thread.ofVirtual().start(() -> {
        if (trailers) {
          protocol.commitTrailers();
        } else {
          protocol.commitHeaders(false, false);
        }
      });
    }
  }
}
