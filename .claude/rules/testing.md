---
paths:
  - "src/test/**/*.java"
---

# Testing

## Comments in tests

### Use case comment

Every test method starts with a `// Use case: <use case>` comment as the first line of its body. Keep it short: what the test exercises and the outcome it expects. One sentence is the target; two is the limit.

- Describe behavior. Do not paraphrase the method name.
- State the expected outcome: the status, result, header, state change, or exception.
- Do not repeat input or expected values from the test (names, strings, numbers, header values). They change with the test and the comment goes stale. Say "a name parameter is echoed in the greeting", not "a name of Daniel returns Hello Daniel".
- Wrap at 120 columns. Continuation lines are ordinary `//` comment lines with no extra indent.

### Step comments

When a test has several logical parts, put a single-line `//` comment above each part saying what it does: set up the server, make the first request, replay the cookie, verify the stored state. Detail that does not fit the use case goes here, next to the code it describes.

- One line per comment. If it needs more, the step is doing too much.
- Only add them where they help. A short test with one request and one assertion needs none.
- The same rule about values applies: describe the step, not the literals in it.

### Example

```java
// Wrong: paraphrases the method name.
@Test
public void chunkedRoundtrip() throws Exception {
  // Use case: Chunked roundtrip.
  ...
}

// Wrong: too long, and it repeats the test's values.
@Test
public void chunkedRoundtrip() throws Exception {
  // Use case: A 4096-byte body sent with Transfer-Encoding: chunked in 1024-byte chunks is reassembled and the handler
  // reads exactly "Hello world" repeated, then the server returns 200 with Content-Length 4096.
  ...
}

// Right
@Test
public void chunkedRoundtrip() throws Exception {
  // Use case: A chunked request body reaches the handler intact and the connection stays open for the next request.
  var received = new AtomicReference<String>();
  HTTPHandler handler = (req, res) -> {
    received.set(new String(req.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    res.setStatus(200);
  };

  try (var server = makeServer("http", handler).start(); var socket = makeClientSocket("http")) {
    // Send a chunked body.
    socket.getOutputStream().write(chunkedRequest(body));
    assertResponseStatus(socket, 200);
    assertEquals(received.get(), body);

    // A second request on the same connection still works.
    socket.getOutputStream().write(simpleGet());
    assertResponseStatus(socket, 200);
  }
}
```

### Why

The method name says which case a test covers. The use case says what correct behavior looks like, so a reader can judge a failing test without reverse-engineering its assertions. Step comments make a long test readable in parts. Keeping values out of both means the comments survive changes to the test data.

## When something is fully tested

A feature is not done until its tests cover every runtime decision it makes. Before calling an API, service or behavior fully tested, walk its implementation and check each of these.

### Validation

Find every runtime validation and give each one a test that shows it accepts valid input and rejects invalid input with the expected error.

- Range checks: test the minimum, the maximum, one below the minimum and one above the maximum.
- Length checks: test empty, the minimum length, the maximum length, and one past the maximum.
- Required values: test null or missing, and blank where blank is rejected.
- Format checks (URIs, header values, names, encodings): test a valid value, each class of invalid value the code distinguishes, and any normalization it performs.
- Assert the error itself: the status, exception type and message or code. A test that only checks "it failed" passes for the wrong reason too often.

### Business logic

Find every branch the code takes at runtime: conditionals, defaults, fallbacks, precedence between settings, error and retry paths, and state transitions. Each one should have a test that drives the code down that branch and asserts the result. If a branch can't be reached from a test, treat that as a design question: the branch may be dead or the code may need a seam.

### Real code over mocks

Test the real runtime code wherever you can. Start a real `HTTPServer` and send real requests, through the JDK client or a raw socket (`BaseSocketTest`, `BaseHTTP2RawTest`) when the client won't produce the bytes you need, and read real files.

- Mock only what you can't run in a test: a third party that has no local instance, a clock, a failure that can't be produced on demand.
- Assert inputs and outputs: the request sent and the response returned, including status, headers and body.
- Assert side effects when the code has them: what the handler observed (parsed request fields, body, cookies), instrumenter counters, whether the handler ran, whether the connection stayed open or was closed, and any files written or deleted.
