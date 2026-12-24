# HTTP/2 Compliance — latte-java HTTP Server

Tracking document for RFC 9113 (HTTP/2) and RFC 7541 (HPACK) conformance. This is the always-current reference for HTTP/2 in this codebase. The original implementation blueprint is `docs/design/2026-05-05-http2-design.md`; later changes have their own dated design docs in `docs/design/`.

Conformance: the full h2spec v2.6.0 suite (147 tests) passes over both h2c prior knowledge and TLS; see Conformance below. gRPC interop is verified for unary, server-streaming, client-streaming and bidi-streaming RPCs.

## Legend

- ✅ **Implemented** — covered by code and tests
- ⚠️ **Partial** — works for the common case, has known gaps or missing tests
- ❌ **Missing** — not implemented; would need work to claim conformance
- 🚫 **Out of scope** — handler responsibility, or deliberately not implemented

Each entry should cite the relevant code and (where applicable) tests.

---

## Architecture overview

HTTP/2 traffic flows through the same accept loop as HTTP/1.1. Each accepted socket gets one virtual thread running a `ConnectionDispatcher`, which uses `ProtocolSelector` (the ALPN result, or a peek at the first bytes on a cleartext listener) to choose `HTTP1Connection` or `HTTP2Connection`. A connection never changes protocol after that.

Within an HTTP/2 connection there are three thread roles, all virtual:

- **Reader** — owns the socket InputStream. Parses frames, dispatches HEADERS/CONTINUATION through HPACK, appends DATA to each stream's body buffer without ever waiting on a handler, applies inbound flow control, handles SETTINGS/PING/GOAWAY/RST_STREAM.
- **Writer** — owns the socket OutputStream and a bounded outbound frame queue. Applies connection-level + per-stream send-window accounting; serializes all writes.
- **Per-stream handler** — one virtual thread per active stream; runs `HTTPHandler.handle(request, response)` exactly as for HTTP/1.1. Reads the request body from the stream's buffer, which the reader fills, and returns the stream's flow-control credit as it reads; writes to the writer's queue.

The handler-facing API (`HTTPRequest`, `HTTPResponse`, `HTTPHandler`) is identical between protocols. Pseudo-headers map onto `HTTPRequest` fields; `getProtocol()` returns `"HTTP/2.0"` for h2 clients that need to discriminate.

Class layout. Everything is in `org.lattejava.http.server.internal.h2` unless noted, and none of it is exported:
- `HTTP2Connection` — the connection: negotiates settings, runs the reader loop, owns GOAWAY and shutdown.
- `HTTP2StreamRegistry` — the streams of one connection: open streams, recently closed and reset stream IDs, the concurrency cap.
- `HTTP2Stream` — per-stream state machine, send and receive windows, and the request body buffer.
- `HTTP2Window` / `HTTP2ConnectionFlowControl` — flow-control window accounting.
- `HTTP2FrameReader` / `HTTP2FrameWriter` — frame codec.
- `HTTP2ConnectionFrameHandler`, `HTTP2HeaderFrameHandler`, `HTTP2DataFrameHandler`, `HTTP2RSTStreamFrameHandler`, `HTTP2WindowUpdateFrameHandler` — what the reader does with each frame type.
- `HTTP2WriterThread` — the writer: a bounded outbound frame queue drained in batches to the socket.
- `HTTP2HandlerDelegate` — runs the handler for one stream on its own virtual thread.
- `HTTP2InputStream` / `HTTP2OutputStream` / `HTTP2OutputProtocol` — the request body buffer (a ring of bytes bounded by the stream's receive window), the DATA writer, and the response header and trailer emitter. Handlers see only `InputStream`/`OutputStream`.
- `HTTP2Tools` — settings negotiation, header validation, and mapping fields onto `HTTPRequest`.
- `HPACKEncoder` / `HPACKDecoder` / `HPACKDynamicTable` / `HPACKStaticTable` / `HPACKHuffman` — RFC 7541.
- `HTTP2RateLimitsTracker` — per-connection sliding-window counters for the DoS limits in the public `HTTP2RateLimits`.
- `HTTPConnection` (in `server.internal`) — interface implemented by both protocols' connections, so the acceptor's reaper is protocol-agnostic.

---

## 1. Transport

| Mode | Status | Notes |
|---|---|---|
| h2 over TLS via ALPN (RFC 7301) | ✅ | Default-on for TLS listeners. Server advertises `["h2", "http/1.1"]`. Off-switch: `HTTPListenerConfiguration.withHTTP2Enabled(false)`. — `HTTP2BasicTest`, `HTTP2ALPNTest` |
| h2c prior-knowledge (cleartext) | ✅ | Opt-in: `HTTPListenerConfiguration.withSniffProtocolVersion(true)`. The selector peeks the first 24 bytes for the connection preface. — `HTTP2H2cPriorKnowledgeTest` |
| h2c via `Upgrade`/101 (cleartext) | ❌ | Intentionally not supported. RFC 9113 deprecated the `Upgrade: h2c` flow in favor of prior-knowledge, so it was removed along with the generic 101 Switching Protocols hook it relied on. Cleartext HTTP/2 is reached via prior-knowledge (above); h2 over TLS is reached via ALPN. |
| Connection preface validation | ✅ | Exact bytes `PRI * HTTP/2.0\r\n\r\nSM\r\n\r\n` required. After a valid preface the first frame must be SETTINGS; anything else gets `GOAWAY(PROTOCOL_ERROR)`, then FIN (not RST) so the client can read it. On an h2c prior-knowledge listener, bytes that are not the preface are parsed as HTTP/1.1; if the first request doesn't parse either, the connection is closed without a response, because the client's protocol is unknown (RFC 9113 §3.4 permits closing without a GOAWAY). A plain HTTP/1.1 listener still answers 400. — `HTTP2ConnectionPrefaceTest`, `HTTP2IdleStreamErrorsTest.invalid_preface_response_completes_cleanly_with_goaway_not_rst`, `HTTP2H2SpecBatch5Test.invalid_preface_on_h2c_listener_closes_cleanly_and_silently` |
| TLS 1.2 minimum (§9.2.1) | ✅ | The JDK disables TLSv1.0/1.1 by default. |
| TLS 1.2 cipher blocklist (§9.2.2) | ❌ | After ALPN selects `h2`, check `SSLSession.getCipherSuite()` against Appendix A blocklist; blocklisted → `GOAWAY(INADEQUATE_SECURITY)`. |
| TLS-level compression forbidden (§9.2) | ✅ | The JDK doesn't expose TLS compression. |
| TLS renegotiation forbidden (§9.2) | ✅ | Server never initiates. Client-initiated renegotiation rejected via JDK system property (deployment recommendation). |

---

## 2. Frame types (RFC 9113 §6)

| Frame | Status | Notes |
|---|---|---|
| `DATA` (0x0) | ✅ | Inbound: appended to the stream's body buffer (`HTTP2InputStream`), which holds at most the stream's receive window; END_STREAM transitions stream state. Outbound: chunked from handler writes by `HTTP2OutputStream`; END_STREAM on close. — `HTTP2FrameReaderTest`, `HTTP2BasicTest` |
| `HEADERS` (0x1) | ✅ | Inbound: HPACK-decoded, builds HTTPRequest. Outbound: response headers + trailers emission. END_HEADERS, END_STREAM, PADDED, PRIORITY flags supported (PRIORITY parsed and discarded). — `HTTP2FrameReaderTest`, `HTTP2BasicTest` |
| `PRIORITY` (0x2) | ✅ | Parsed and otherwise ignored per RFC 9113 §5.3; RFC 7540's priority scheme is deprecated. The one rule enforced is §5.3.1: a stream that depends on itself, in a PRIORITY frame or in the priority fields of HEADERS, is a stream error PROTOCOL_ERROR. For HEADERS the check runs after the HPACK decode, so the dynamic table stays in step. — `HTTP2FrameReaderTest`, `HTTP2H2SpecBatch5Test.priority_with_self_dependency_triggers_protocol_error`, `headers_with_self_dependency_triggers_protocol_error` |
| `RST_STREAM` (0x3) | ✅ | Inbound: cancels stream handler thread, drops queued writes. A reset from either side fails the handler's read of the request body at once (`HTTP2InputStream.abort`). Outbound: stream error responses. After the server resets a stream, frames the peer already had in flight on it are ignored (RFC 9113 §5.1): DATA and WINDOW_UPDATE always, and one header block (the trailers) while the stream is among the 100 most recently reset. That block is still HPACK-decoded and held to the header list limit. Any later HEADERS on the ID is a connection error. — `HTTP2RawFrameTest`, `HTTP2BasicTest` |
| `SETTINGS` (0x4) | ✅ | Initial server settings sent on connection start; ACK on inbound. Settings flood mitigation (rate-limit). — `HTTP2FrameReaderTest`, `HTTP2BasicTest` |
| `PUSH_PROMISE` (0x5) | 🚫 | Not emitted (`SETTINGS_ENABLE_PUSH=0`). Inbound from client → connection error PROTOCOL_ERROR (clients must not push). |
| `PING` (0x6) | ✅ | Inbound: respond with ACK. Rate-limited. The server never sends a PING of its own. — `HTTP2FrameReaderTest`, `HTTP2BasicTest` |
| `GOAWAY` (0x7) | ✅ | Outbound on shutdown / protocol error / DoS threshold. Inbound: stop opening new streams; existing streams complete. Graceful shutdown (RFC 9113 §6.8) sends `GOAWAY(2^31-1, NO_ERROR)`, refuses new streams with `REFUSED_STREAM` and ignores the frames that follow on them (their DATA still counts against the connection window and their header blocks are still HPACK-decoded), lets in-flight streams finish, then sends a final `GOAWAY(NO_ERROR)` with the highest processed stream-id and closes. Streams still running after `withShutdownDuration` (default 10s) are interrupted and the socket is closed. — `HTTP2RawFrameTest`, `HTTP2BasicTest`, `HTTP2GoawayTest` |
| `WINDOW_UPDATE` (0x8) | ✅ | Inbound: extends a send-window. Outbound: returns receive-window credit. Connection credit is returned by the reader as DATA arrives, once the window is below half. Stream credit is returned by the handler's thread as it reads the body, once half the window has been read. Not rate-limited. — `HTTP2FrameReaderTest`, `HTTP2BasicTest` |
| `CONTINUATION` (0x9) | ✅ | Continues a HEADERS or PUSH_PROMISE block when it exceeds MAX_FRAME_SIZE. Both directions supported. CONTINUATION-flood mitigation via MAX_HEADER_LIST_SIZE-bounded accumulator (CVE-2024-27316) and a limit on the CONTINUATION frames of one header block; see §10. — `HTTP2FrameReaderTest`, `HTTP2RawFrameTest`, `HTTP2SecurityTest` |
| Unknown frame types | ✅ | Ignored per RFC 9113 §5.5. — `HTTP2RawFrameTest` |

---

## 3. HPACK (RFC 7541)

| Feature | Status | Notes |
|---|---|---|
| Static table (61 entries, Appendix A) | ✅ | — `HPACKDecoderTest`, `HPACKEncoderTest` |
| Dynamic table | ✅ | Capped at `SETTINGS_HEADER_TABLE_SIZE` (default 4096, configurable). — `HPACKDynamicTableTest` |
| Dynamic-table-size-update signal (§6.3) | ✅ | Emitted on size-down acknowledgment. Inbound, an update is legal only before the first field of a header block (RFC 7541 §4.2); one after a field is `GOAWAY(COMPRESSION_ERROR)`. — `HPACKDynamicTableTest`, `HTTP2H2SpecBatch5Test.hpack_size_update_after_header_field_triggers_compression_error` |
| Indexed header field (§6.1) | ✅ | — `HPACKDecoderTest`, `HPACKEncoderTest` |
| Literal with incremental indexing (§6.2.1) | ✅ | — `HPACKDecoderTest`, `HPACKEncoderTest` |
| Literal without indexing (§6.2.2) | ✅ | Used for sensitive headers (Authorization, Set-Cookie). — `HPACKDecoderTest`, `HPACKEncoderTest` |
| Literal never-indexed (§6.2.3) | ✅ | Available for handler-marked-sensitive headers (future API). — `HPACKDecoderTest`, `HPACKEncoderTest` |
| Huffman coding (Appendix B) | ✅ | Static code table. — `HPACKHuffmanTest` |
| Header-name validation | ✅ | RFC 9113 §8.2.1 — a name must be a non-empty token with no uppercase ASCII. Stream error PROTOCOL_ERROR. — `HTTP2Tools.validateHeaders`, `HTTP2HeaderValidationTest` |
| Header-value validation | ✅ | RFC 9113 §8.2.1 — NUL, CR or LF anywhere, or SP/HTAB at either end, makes the request malformed. Stream error PROTOCOL_ERROR. — `HTTP2Tools.validateHeaders`, `HTTP2HeaderValidationTest` |
| `MAX_HEADER_LIST_SIZE` enforcement | ✅ | Cumulative byte budget enforced on the HEADERS+CONTINUATION accumulator in the `HTTP2Connection` reader loop. The limit is `maxRequestHeaderSize`. GOAWAY(ENHANCE_YOUR_CALM) when exceeded. — `HTTP2SecurityTest.continuation_flood_triggers_goaway` |

**HPACK index 0** in an indexed-header-field representation is invalid (RFC 7541 §6.1 reserves index 0). The decoder throws `IOException`; `HTTP2HeaderFrameHandler` maps that to `GOAWAY(COMPRESSION_ERROR)` (RFC 9113 §4.3 — HPACK malformations are connection errors). — `HPACKDecoderTest.decode_index_zero_throws_ioexception_per_rfc_7541_section_2_1`, `HTTP2SecurityTest.hpack_index_zero_yields_goaway_compression_error`

---

## 4. Stream lifecycle (RFC 9113 §5.1)

| Feature | Status | Notes |
|---|---|---|
| State machine: idle / open / half-closed (local) / half-closed (remote) / closed | ✅ | Encoded in `HTTP2Stream.applyEvent`. Reserved states unused (no push). — `HTTP2StreamTest` |
| `MAX_CONCURRENT_STREAMS` enforcement | ✅ | Default 100, configurable. New HEADERS over cap → `RST_STREAM(REFUSED_STREAM)`. — `HTTP2HeaderFrameHandler`, `HTTP2ConcurrencyCapReleaseTest` |
| Stream-id ordering (client odd, monotonic) | ✅ | Stream-id ≤ highest-seen → connection error PROTOCOL_ERROR. — `HTTP2RawFrameTest.decreasing_stream_id_triggers_protocol_error` |
| Frames on an idle stream | ✅ | DATA or WINDOW_UPDATE on a stream ID the client has not opened yet → connection error PROTOCOL_ERROR. — `HTTP2IdleStreamErrorsTest` |
| DATA on a closed stream | ✅ | A stream that closed in both directions is remembered as closed: DATA on it → `GOAWAY(STREAM_CLOSED)`. A stream the server answered early, while the client's half was still open, is not: DATA the client already had in flight is ignored (§6.1). — `HTTP2H2SpecBatch5Test.data_on_completed_stream_triggers_stream_closed`, `data_after_early_response_on_open_request_is_ignored` |
| Second HEADERS without END_STREAM | ✅ | A HEADERS frame after the request headers must be trailers and so must end the stream (§8.1); without END_STREAM it is a stream error PROTOCOL_ERROR, not STREAM_CLOSED. — `HTTP2H2SpecBatch5Test.second_headers_without_end_stream_triggers_protocol_error` |
| Stream-error vs connection-error classification (§5.4) | ✅ | Per-frame violation rules; connection-level errors → GOAWAY + close. Implicit in current handlers. |
| Trailing HEADERS frame (request-side trailers) | ✅ | A HEADERS frame with END_STREAM on an open stream is validated as trailers and added to the request before the body reports its end. — `HTTP2HeaderFrameHandler.handleTrailers`, `HTTP2RawFrameTest.request_trailers_accepted_not_reset_as_stream_closed` |
| Trailing HEADERS frame (response-side trailers) | ✅ | Final HEADERS frame with END_STREAM, after the final DATA, when the handler set trailers. — `HTTP2OutputProtocol.commitTrailers`, `GRPCInteropTest` |

---

## 5. Flow control (RFC 9113 §5.2, §6.9)

| Feature | Status | Notes |
|---|---|---|
| Connection-level send-window | ✅ | Outbound DATA takes connection credit as well as stream credit; a stream-0 WINDOW_UPDATE returns it. — `HTTP2Window`, `HTTP2OutputStream`, `HTTP2FlowControlTest` |
| Per-stream send-window | ✅ | The handler thread blocks in `HTTP2OutputStream` when the stream is out of credit and is woken by WINDOW_UPDATE (signed comparison, see below). — `HTTP2Stream`, `HTTP2OutputStream` |
| Connection-level receive-window | ✅ | Default 1 MiB, `HTTP2Configuration.withConnectionWindowSize`. Tracked by the reader and returned as DATA arrives, once the window is below half. It does not bound memory; the stream window does. — `HTTP2ConnectionFlowControl`, `HTTP2DataFrameHandler` |
| Per-stream receive-window | ✅ | Replenished as the handler reads the request body, in one WINDOW_UPDATE once half the configured window has been read (padding counts as read on arrival). Nothing is returned for a body nobody reads, so the window bounds the bytes held for a stream. A stream that opens before the client acknowledges the server's SETTINGS gets at least the protocol default of 65,535, and is adjusted by the difference at the acknowledgment (§6.9.2). — `HTTP2InputStream`, `HTTP2RequestBodyFlowControlTest`, `HTTP2InputStreamTest` |
| `SETTINGS_INITIAL_WINDOW_SIZE` | ✅ | Default 65535 (RFC default), configurable via `HTTP2Configuration.withInitialWindowSize`. |
| Window-size change retroactive adjustment (§6.9.2) | ✅ | When peer's `INITIAL_WINDOW_SIZE` changes mid-connection, all open streams' send-windows adjusted by the delta. — `HTTP2ConnectionFrameHandler`, `HTTP2FlowControlTest.send_window_can_go_negative_after_settings_decrease` |
| Flow-control disabled for DATA flag | 🚫 | RFC 9113 doesn't define a way to disable flow control. |

**Send-window signed-comparison invariant.** RFC 9113 §6.9.2 allows the send-window to become **negative** when peer SETTINGS retroactively shrinks `INITIAL_WINDOW_SIZE` below the bytes a sender has already in flight. Code that gates a send on available credit MUST use signed comparison (`window >= bytes`), not `window > 0`, and the window field must stay an `int` (not `long`/`unsigned`). This is an easy regression — a "harden against negative" refactor that flips to unsigned arithmetic would silently break §6.9.2 conformance. The current flow-control accounting in `HTTP2Stream` and `HTTP2OutputStream` follows this convention. — `HTTP2FlowControlTest.send_window_can_go_negative_after_settings_decrease`

---

## 6. Pseudo-headers and request mapping (RFC 9113 §8.3)

| Feature | Status | Notes |
|---|---|---|
| `:method`, `:scheme`, `:path` required | ✅ | All three must be present and exactly once for non-CONNECT requests (RFC 9113 §8.3.1). `:authority` is mapped to the `Host` header and is not itself required, but a request must name a host: see the next two rows. Validation order: pseudo-headers must precede regular headers. CONNECT-specific pseudo-header rules (§8.5) deferred until the method is supported. |
| No `:authority` and no `Host`, or only empty ones | ✅ | Stream error PROTOCOL_ERROR. RFC 9113 §8.3.1 doesn't require `:authority`, but an `http` or `https` URI with an empty host is invalid (RFC 9110 §4.2.1, §4.2.2) and the request would reach the handler with no host: `getHost()` null and `getBaseURL()` unusable. HTTP/1.1 answers the same request with a 400. An empty value counts as absent. — `HTTP2Tools.validateHeaders`, `HTTP2HeaderValidationTest` |
| `Host` that differs from `:authority`, or more than one `Host` | ✅ | Stream error PROTOCOL_ERROR (RFC 9113 §8.3.1). `:authority` becomes the request's `Host` header, so a different or repeated `host` field would give the handler two answers for the host of one request. The comparison is exact: another port or another case is a different value. A request with only `:authority`, only `host`, or both with the same value is served. — `HTTP2Tools.validateHeaders`, `HTTP2HeaderValidationTest` |
| Connection-specific headers forbidden (`Connection`, `Keep-Alive`, `Transfer-Encoding`, `Upgrade`, `Proxy-Connection`) | ✅ | Stream error PROTOCOL_ERROR. — `HTTP2Tools.validateHeaders`, `HTTP2HeaderValidationTest` |
| Uppercase in header name forbidden | ✅ | Stream error PROTOCOL_ERROR. — `HTTP2Tools.validateHeaders`, `HTTP2HeaderValidationTest` |
| `:authority` or `Host` value that is not a host and port | ✅ | Stream error PROTOCOL_ERROR (RFC 9113 §8.3.1: `:authority` MUST NOT include userinfo). Both values go through the check HTTP/1.1 uses for `Host`, `HTTPTools.isValidHost`: a registered name, an IPv4 address or an IPv6 address in square brackets, with an optional port up to 65535. An empty value is not judged by this check. — `HTTP2Tools.validateHeaders`, `HTTP2HeaderValidationTest` |
| `Cookie` coalescing across multiple headers | ⚠️ | RFC 9113 §8.2.3 lets a client split `Cookie` across several fields. They are not joined with `; `: each reaches the handler as its own `Cookie` header value, in order, and when two carry the same cookie name the first wins. — `HTTP2RawFrameTest.cookies_split_across_header_fields_first_wins` |
| `getProtocol()` returns `"HTTP/2.0"` | ✅ | For handlers that need to discriminate. — `HTTP2BasicTest.get_round_trip_h2` |
| `isKeepAlive()` returns `true` on h2 | ✅ | Multiplexed h2 connections are persistent by definition; the per-request close concept doesn't apply. — `HTTPRequest.isKeepAlive` |
| Strip h1.1-only response headers (`Connection`, `Keep-Alive`, `Transfer-Encoding`, `Upgrade`, `Proxy-Connection`) on h2 emit | ✅ | Connection-specific headers forbidden on h2 (RFC 9113 §8.2.2). Stripped (logged at debug), not error-failed. — `HTTP2BasicTest.h1_only_response_headers_stripped_on_h2` |

---

## 7. Trailers

| Feature | Status | Notes |
|---|---|---|
| Response trailers — h2 | ✅ | `HTTPResponse.setTrailer/addTrailer/getTrailers`. Emitted as final HEADERS frame with END_STREAM after final DATA. Tested via gRPC unary and server-streaming routes (grpc-status trailer round-trips correctly). — `GRPCInteropTest` |
| Response trailers — h1.1 | ✅ | Same API. Forces `Transfer-Encoding: chunked`. Emitted after `0\r\n` per RFC 9112 §7.1.2. Auto-set `Trailer:` header. Honor `TE: trailers` request signaling. |
| Trailers-only response (no body) | ❌ | gRPC failed-RPC pattern: HEADERS without END_STREAM (response headers) followed by HEADERS with END_STREAM (trailers). |
| Request trailers — h2 | ✅ | `HTTPRequest.getTrailer/getTrailers/getTrailerMap/hasTrailers`. Available once the request body has been read to its end. — `HTTP2HeaderFrameHandler.handleTrailers` |
| Request trailers — h1.1 | ✅ | Same API. Populated from `ChunkedInputStream` trailer parse. |
| Trailer-name deny-list (RFC 9110 §6.5.2) | ✅ | `setTrailer`/`addTrailer` throws `IllegalArgumentException` for forbidden names. Full enumerated list lives on `HTTPValues.ForbiddenTrailers` and covers framing, routing, request modifiers, authentication, response control, and connection management headers — see the dated design doc for the exact set. |

---

## 8. Settings (RFC 9113 §6.5.2)

Initial server settings are sent in the first SETTINGS frame after the connection preface. — `HTTP2SettingsTest`, `HTTP2ConfigurationTest`, `HTTP2ConnectionPrefaceTest`

| Setting | Default | Configurable | Configuration knob |
|---|---|---|---|
| `SETTINGS_HEADER_TABLE_SIZE` | 4096 | ✅ | `HTTP2Configuration.withHeaderTableSize(int)` |
| `SETTINGS_ENABLE_PUSH` | 0 (disabled) | no | Push is out of scope; always 0. |
| `SETTINGS_MAX_CONCURRENT_STREAMS` | 100 | ✅ | `HTTP2Configuration.withMaxConcurrentStreams(int)` |
| `SETTINGS_INITIAL_WINDOW_SIZE` | 65535 | ✅ | `HTTP2Configuration.withInitialWindowSize(int)` |
| `SETTINGS_MAX_FRAME_SIZE` | 16384 | ✅ | `HTTP2Configuration.withMaxFrameSize(int)` (max 16777215) |
| `SETTINGS_MAX_HEADER_LIST_SIZE` | 128 KB | ✅ | No knob of its own: it is `HTTPServerConfiguration.withMaxRequestHeaderSize`, shared with HTTP/1.1. A disabled limit (`-1`) is advertised as 2^31-1. |

The server does not enforce a deadline for the peer's SETTINGS ACK (RFC 9113 §6.5.3) and never sends `SETTINGS_TIMEOUT`. ❌

Inbound SETTINGS rate-limited (DoS protection); see §10.

---

## 9. Error codes (RFC 9113 §7)

All standard error codes are defined in `HTTP2ErrorCode`. Each is emitted at the trigger below unless the row says otherwise:

| Code | Used when |
|---|---|
| `NO_ERROR` (0x0) | Graceful GOAWAY on shutdown. |
| `PROTOCOL_ERROR` (0x1) | Pseudo-header violations, illegal frame for state, stream-id reuse, etc. |
| `INTERNAL_ERROR` (0x2) | Unhandled handler exception that escapes the dispatcher. |
| `FLOW_CONTROL_ERROR` (0x3) | Peer exceeds advertised window. |
| `SETTINGS_TIMEOUT` (0x4) | Not emitted: the peer's SETTINGS ACK has no deadline (§8). |
| `STREAM_CLOSED` (0x5) | Frame on stream already closed. |
| `FRAME_SIZE_ERROR` (0x6) | Frame larger than MAX_FRAME_SIZE; malformed length on fixed-size frames. |
| `REFUSED_STREAM` (0x7) | New HEADERS over MAX_CONCURRENT_STREAMS. |
| `CANCEL` (0x8) | Handler cancelled mid-execution. |
| `COMPRESSION_ERROR` (0x9) | HPACK decoding failure. |
| `CONNECT_ERROR` (0xa) | CONNECT-method tunneling — not implemented (we're not a proxy). |
| `ENHANCE_YOUR_CALM` (0xb) | DoS rate-limit threshold crossed; see §10. |
| `INADEQUATE_SECURITY` (0xc) | Not emitted: the TLS 1.2 cipher blocklist is not implemented (§1). |
| `HTTP_1_1_REQUIRED` (0xd) | Reserved; not currently emitted (we don't downgrade). |

**Malformed `content-length` header.** An unparseable or negative value is a stream error of type `PROTOCOL_ERROR` (RFC 9113 §8.1.2.6). The check runs in `HTTP2HeaderFrameHandler` before the handler is spawned; the stream is reset and never registered. This matches the behavior of nghttp2, Caddy, and Apache Traffic Server. — `HTTP2SecurityTest.malformed_content_length_yields_rst_stream_protocol_error`

---

## 10. Security and DoS mitigations

| Concern | Status | Notes |
|---|---|---|
| `MAX_CONCURRENT_STREAMS` enforcement | ✅ | See §4. |
| Rapid Reset (CVE-2023-44487) | ✅ | Default: >100 client RST_STREAMs in 30 s → `GOAWAY(ENHANCE_YOUR_CALM)`. Configurable via `HTTP2RateLimits`. — `HTTP2SecurityTest.rapid_reset_triggers_goaway` |
| CONTINUATION flood (CVE-2024-27316) | ✅ | Cumulative accumulator bounded by `MAX_HEADER_LIST_SIZE`; exceeding it sends GOAWAY(ENHANCE_YOUR_CALM). — `HTTP2SecurityTest.continuation_flood_triggers_goaway` |
| Empty CONTINUATION flood | ✅ | Empty CONTINUATION frames add nothing to the accumulator, so the CONTINUATION frames of one header block are counted too (RFC 9113 §10.5). The limit is `maxRequestHeaderSize / 16384 + 8`: a block of the largest size allowed, sent in frames of the smallest `SETTINGS_MAX_FRAME_SIZE`, fits in the first term, and 8 more allow for a sender that splits a block before its frames are full. That is 16 at the default 128 KB. One frame more sends GOAWAY(ENHANCE_YOUR_CALM). — `HTTP2SecurityTest.empty_continuation_flood_triggers_goaway_at_boundary`, `HTTP2FrameReaderTest` |
| PING flood | ✅ | Default: >10 PING/s → `GOAWAY(ENHANCE_YOUR_CALM)`. — `HTTP2SecurityTest.ping_flood_triggers_goaway` |
| SETTINGS flood | ✅ | Same shape. — `HTTP2SecurityTest.settings_flood_triggers_goaway` |
| Empty-DATA flood (zero-length DATA without END_STREAM) | ✅ | Default: >100 in 30 s → `GOAWAY(ENHANCE_YOUR_CALM)`. — `HTTP2SecurityTest` |
| WINDOW_UPDATE flood | 🚫 | Valid WINDOW_UPDATE frames aren't rate limited; a fixed rate cuts off clients that return credit after every DATA frame. A zero increment and an overflow past 2^31-1 are errors (§6.9, §6.9.1). — `HTTP2SecurityTest.window_update_per_data_frame_download_completes` |
| Slow-read | ✅ | The `MinimumWriteThroughput` check covers the writer thread; a client that stops reading or stops returning window credit is evicted. — `HTTP2LifecycleTest` |
| Slow / stuck handler stalling other streams on the same connection | ✅ | The connection reader never waits on a handler. A request body is held in memory up to the stream's receive window, and stream credit is returned as the handler reads (RFC 9113 §5.2), so a handler that isn't reading stops only its own client. Nothing ends that one stream on its own: the processing timeout is connection-wide, so a handler that never reads or answers is ended by it only once the whole connection has been quiet for that long, and the connection then closes with `GOAWAY(ENHANCE_YOUR_CALM)`. While other streams on the connection keep moving, the stuck stream stays until its handler returns or the connection closes. |
| Header-name/value validation | ✅ | See §3. — `HTTP2Tools.validateHeaders` |
| Response-splitting defense | ✅ | Shared choke point `HTTPTools.validateResponse`, called by `writeResponsePreamble` (h1.1) and `HTTP2OutputProtocol.commitHeaders` (h2) before anything reaches the wire. — `ResponseSplittingTest.h2RejectsBadCookieValue` / `h2RejectsBadHeaderValue` Trailer validation is deferred on both protocols (see docs/design/2026-07-08-h2-response-cookies-design.md, Out of scope). |

**Body-size limits.** `HTTPServerConfiguration.maxRequestBodySize` (a per-Content-Type map with wildcard support) is enforced on HTTP/2 requests via the same `HTTPInputStream` boundary check used on HTTP/1.1. The cap is resolved per request via `HTTPTools.getMaxRequestBodySize` against `request.getContentType()` and passed to the `HTTPInputStream` constructor in `HTTP2HeaderFrameHandler.handleNewStream`. The `MultipartConfiguration` (file upload policy, `maxFileSize`, `maxFileCount`) is applied to each request's `MultipartStreamProcessor` immediately before the `HTTPInputStream` is constructed, matching `HTTP1Connection` behavior. A `ContentTooLargeException` from the read path surfaces as a 413 response on both transports.

---

## 11. Server push (RFC 9113 §8.4)

🚫 **Out of scope.** Browsers (Chrome 106+, Firefox) removed support; gRPC doesn't use it; the replacement story (Early Hints / 103) is a separate feature track. We advertise `SETTINGS_ENABLE_PUSH=0` and reject inbound `PUSH_PROMISE` as connection error PROTOCOL_ERROR (clients are forbidden from pushing). Major peer servers (Jetty, Tomcat, Netty) ship push disabled-by-default; we go further and don't ship the API at all.

---

## 12. Configuration knobs

### `HTTPListenerConfiguration`

— `HTTPListenerConfigurationHTTP2Test`

| Knob | Default | Notes |
|---|---|---|
| `withHTTP2Enabled(boolean)` | `true` | Controls ALPN advertisement of `h2` on a TLS listener. |
| `withSniffProtocolVersion(boolean)` | `false` | Opt-in h2c prior-knowledge on a cleartext listener: the selector peeks the first 24 bytes for the connection preface. Required for cleartext gRPC. |

### `HTTP2Configuration`

Reached through `HTTPServerConfiguration.withHTTP2(http2 -> ...)`. — `HTTP2ConfigurationTest`, `HTTPServerConfigurationHTTP2Test`

| Knob | Default | RFC reference |
|---|---|---|
| `withHeaderTableSize(int)` | 4096 | §6.5.2 |
| `withInitialWindowSize(int)` | 65535 | §6.5.2 — per-stream receive window; bounds the request-body bytes held for a stream |
| `withConnectionWindowSize(int)` | 1 MiB | §6.9 — connection-level receive window |
| `withMaxConcurrentStreams(int)` | 100 | §6.5.2 |
| `withMaxFrameSize(int)` | 16384 | §6.5.2 (max 16777215) |
| `withRateLimits(Consumer<HTTP2RateLimits>)` | see §10 | Limits and windows for RST_STREAM, PING, SETTINGS and empty DATA |

`SETTINGS_ENABLE_PUSH` is fixed at 0 (push out of scope). `SETTINGS_MAX_HEADER_LIST_SIZE` follows `withMaxRequestHeaderSize` (§8).


---

## 13. Peer comparison

How latte-java's HTTP/2 surface compares against the Java ecosystem leaders. Captured at the time of this doc; revise as peers evolve.

| Feature | latte-java | Jetty 12 | Tomcat 11 | Netty 4 | Undertow 2 | Helidon Níma 4 |
|---|---|---|---|---|---|---|
| h2 over TLS-ALPN | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| h2c prior-knowledge | ✅ (opt-in) | ✅ (opt-in) | ✅ (opt-in) | ✅ | ✅ | ✅ |
| h2c via Upgrade/101 | ❌ (removed — RFC 9113 deprecated) | ✅ (opt-in) | ✅ (opt-in) | ✅ | ✅ | ✅ |
| Default-on for TLS | ✅ | ✅ | ✅ | (config) | (config) | ✅ |
| HPACK | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| Server push | 🚫 (no API) | ⚠️ disabled-default | ⚠️ disabled-default | ⚠️ | ⚠️ | ❌ |
| Response trailers | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| Request trailers | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| gRPC interop tested | ✅ (four RPC patterns) | ⚠️ via grpc-jetty | ⚠️ via servlet adapter | ✅ (native) | ⚠️ | ✅ |
| Rapid Reset mitigation | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| CONTINUATION flood mitigation | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| Configurable concurrency cap | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| Configurable initial window | ✅ | ✅ | ✅ | ✅ | ✅ | ✅ |
| Virtual-thread per stream | ✅ | ⚠️ (config) | ⚠️ (config) | ❌ (event loop) | ❌ | ⚠️[^nima] |

[^nima]: Helidon Níma uses virtual threads as carrier threads for its event loop, not strictly virtual-thread-per-stream the way latte-java does. End behavior is similar; the architectural shape differs. Worth a footnote so the comparison is honest.

The last row is our differentiator. Pure virtual-thread + blocking-I/O code is unique among Java performance leaders.

---

## Performance

Current numbers, scenarios and the benchmark method are in `benchmarks/BENCHMARKS.md` and `benchmarks/README.md`. The design choices that came out of profiling and are still in the code:

- The writer thread wraps the socket in a 64 KiB `BufferedOutputStream` and drains the outbound queue in batches (`HTTP2WriterThread`), so many frames go out per `write` call. — `HTTP2WriterCoalescingTest`
- A request with no body gets the shared `EmptyHTTPInputStream` on both protocols, with no per-request buffer or stream wrapper.
- `HPACKHuffman.decode` is table-driven, four bits at a time. `HPACKStaticTable` lookups are hash lookups.
- Header names are lowercased by `HTTPTools.asciiLowerCase`, which returns the same string when it is already lowercase ASCII.
- Rate-limit counters are per connection (`HTTP2RateLimitsTracker`); `HTTP2RateLimits` holds only the limits.
- `OutputStream.flush()` is honored literally: each call emits the buffered bytes as DATA. SSE, long polling and gRPC server streaming depend on it.

### Known deviations and open items

- The HPACK encoder writes string literals without Huffman coding. Responses are valid but larger on the wire than they could be.
- `HPACKDynamicTable` sizes an entry by `String.length()`, not UTF-8 octets (RFC 7541 §4.1). A value with multi-byte characters is under-counted, so the table can hold slightly more than its limit. Header names and values are ASCII in practice.
- A handler can commit a response before the reader sees a later protocol violation on the same stream. The client then gets the response followed by the error frame. h2spec passes on both orders.

---

## Conformance

h2spec v2.6.0 runs fully clean: 147 tests, 147 passed, 0 skipped, 0 failed, over both h2c prior knowledge and TLS with ALPN. `H2SpecHarnessTest` runs the suite, pins the set of known failures to the empty set and fails if any case is skipped. Wire-level regression tests for the cases that once failed are in `HTTP2H2SpecBatch3Test`, `HTTP2H2SpecBatch4Test` and `HTTP2H2SpecBatch5Test`.

If a case starts failing, record it here with its section, what h2spec expected and what the server sent, and add it to the known set in `H2SpecHarnessTest`.

---

## Roadmap

**Status:** Phases 1–3 are complete except the TLS 1.2 cipher blocklist (§1) (frame codec, HPACK, stream state machine, flow control, `HTTP2Connection` runtime, `ProtocolSelector`, ALPN, DoS limits, and both transport modes — h2-over-TLS and h2c prior-knowledge — are live; the h2c-via-Upgrade/101 mode was removed as deprecated by RFC 9113). Phase 4 is complete: **h2spec runs fully clean** (147 tests, 147 passed, 0 skipped, 0 failed over both h2c prior knowledge and TLS — see Conformance), and gRPC interop plus JDK HttpClient round-trips are verified. Phase 5 benchmarks are published (see Performance summary).

**Phase 1 — Foundations:**
- Trailers API on `HTTPRequest` and `HTTPResponse`, working for HTTP/1.1.
- Frame codec, HPACK, stream state machine, flow control — all unit-test passable in isolation.

**Phase 2 — Connection runtime:**
- `HTTP2Connection` with reader/writer/handler-thread roles.
- `ProtocolSelector` integrated into the per-connection thread (`ConnectionDispatcher`).
- ALPN advertisement configured on TLS listeners.
- TLS cipher blocklist enforcement. Not done.
- DoS rate limits.

**Phase 3 — Transport modes:**
- h2 over TLS — first protocol live.
- h2c prior-knowledge.

**Phase 4 — Conformance and interop:**
- `h2spec` clean run.
- gRPC interop tests (unary, server-streaming, client-streaming, bidi-streaming).
- JDK HttpClient round-trips for everything in the compliance matrix.

**Phase 5 — Polish:**
- Performance benchmarks vs. h1.1 and vs. Jetty/Helidon.
- Documentation: this doc updated to ✅, peer comparison kept current.

**Out of scope for /2:**
- Server push API (deliberately).
- RFC 9218 Priority header / `priority-update` frame (revisit when ecosystem catches up).
- HTTP/2 client (this library has no client at all yet).
- HTTP/3 — separate transport, separate spec.
