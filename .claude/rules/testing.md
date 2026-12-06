---
paths:
  - "src/test/**/*.java"
---

# Testing

## Use case comment

Every test method starts with a `// Use case: <use case>` comment as the first line of its body. Keep it short: one or two sentences saying what behavior the test exercises and the outcome it expects (the status, value, header, exception or state it asserts).

- Describe the behavior. Do not paraphrase the method name.
- Do not name specific input values. Inputs change, and a comment that quotes them drifts out of sync with the code.
- Wrap at 120 columns. Continuation lines are ordinary `//` comment lines with no extra indent.
- One use case comment per test. If the test would otherwise open with a comment stating its intent, write that intent as the use case rather than adding a second comment.

## Section comments

Longer tests get a single-line `//` comment at the start of each logical section (setup, the action under test, a follow-up action, the assertions on resulting state) when that helps a reader follow the test. Short tests don't need them. Like the use case, a section comment says what the section is for, not which values it uses.

### Example

```java
// Wrong: restates the method name and quotes inputs
@Test
public void contentLengthTooLarge() throws Exception {
  // Use case: Content-Length of 1025 with max 1024 returns 413.
  ...
}

// Right
@Test
public void contentLengthTooLarge() throws Exception {
  // Use case: A request whose declared Content-Length exceeds the configured maximum is rejected with a 413
  // before the handler runs.

  // Server configured with a small request body limit
  ...

  // Send a body one byte past the limit
  ...

  // The handler was never invoked
  ...
}
```

## When something is fully tested

A feature, API or behavior is fully tested when every rule it enforces at runtime and every decision it makes has a test that proves the outcome. To check:

1. Read the runtime validation in the code under test and list every check. Each one needs a test that triggers it and asserts the result. Range and length checks need boundary tests: the largest accepted value, the smallest rejected value, and the minimum where one exists. A limit tested only far past the boundary doesn't prove where the boundary is.
2. Read the business logic and list every branch that changes observable behavior. Each one needs a test that drives that branch and asserts the result.
3. Configuration methods that validate their arguments need tests for the accepted range and the rejected values, plus at least one test showing the setting actually changes runtime behavior.

## Prefer real code over mocks

Test the real runtime code with as little mocking as possible. Start the real server and send real requests rather than stubbing collaborators. Assert both what went in and what came out: the response the client sees, and any state the code changed (parsed request fields, counters, database rows, whether a handler ran, whether a connection stayed open). Unit tests that call a parser or stream directly are fine for that class's own edge cases, but they don't replace a test through the full request path.

## Why

The method name says which case a test covers. The use case comment says why that case matters and what correct behavior looks like, so a reader can judge a failing test without reverse-engineering its assertions. The "fully tested" bar exists so coverage is judged against the code's actual rules and branches, not against a line-coverage number.
