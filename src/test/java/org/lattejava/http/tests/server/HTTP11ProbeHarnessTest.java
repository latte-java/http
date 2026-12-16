/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import java.nio.file.Files;

import static org.testng.Assert.*;

/**
 * Boots a server with the default configuration on a random port and runs the Http11Probe conformance suite against it
 * from a Docker container. Marked with the "http11probe" group so it is excluded from the normal {@code latte test}
 * run; included by the {@code int-http11probe} target.
 *
 * @author Daniel DeGroff
 */
public class HTTP11ProbeHarnessTest extends BaseTest {
  private static final Path IMAGE_FILE = Path.of("build/http11probe-image.txt");

  // Every case that doesn't pass, with the verdict the probe gives it and why. The probe's Warn means the RFC allows
  // both behaviors. Pinning the exact set so that a new failure, a changed verdict, or a case that newly passes all
  // break the run and force an intentional update here.
  private static final Map<String, Known> KNOWN_NON_PASSING = Map.ofEntries(
      known("COMP-ASTERISK-WITH-GET", "Fail", "The request-target reaches the handler as the path, and the probe's handler answers every path."),
      known("COMP-CHUNKED-NO-FINAL", "Fail", "A body read that times out in the handler is answered with a 500 where the probe accepts a 400 or no response."),
      known("COMP-HOST-WITH-PATH", "Fail", "Open defect: the Host value isn't checked against the Host grammar, so a path in it is accepted."),
      known("COMP-HOST-WITH-USERINFO", "Fail", "Open defect: the Host value isn't checked against the Host grammar, so userinfo in it is accepted."),
      known("COMP-METHOD-CONNECT", "Fail", "CONNECT reaches the handler like any other method, and the probe's handler answers it with a framed 200."),
      known("COMP-POST-CL-UNDERSEND", "Fail", "A body read that times out in the handler is answered with a 500 where the probe accepts a 400 or no response."),
      known("MAL-CHUNK-SIZE-OVERFLOW", "Fail", "Open defect: an over-long chunk size fails the handler's read with a ChunkException, which is answered with a 500."),
      known("SMUG-MULTIPLE-HOST-COMMA", "Fail", "Open defect: the Host value isn't checked against the Host grammar, so a comma-separated list is accepted."),
      known("COMP-ABSOLUTE-FORM", "Warn", "An absolute-form target is accepted but reaches the handler unparsed, so it isn't routed by its path."),
      known("COMP-ACCEPT-NONSENSE", "Warn", "Content negotiation is the handler's job."),
      known("COMP-DUPLICATE-CT", "Warn", "Repeated Content-Type headers are passed to the handler."),
      known("COMP-GET-WITH-CL-BODY", "Warn", "A body on a GET is read and framed like any other body."),
      known("COMP-HOST-EMPTY-ABSOLUTE-FORM", "Warn", "An empty Host is rejected even when the target is in absolute-form."),
      known("COMP-HTTP10-NO-HOST", "Warn", "Host is required on HTTP/1.0 requests too."),
      known("COMP-HTTP12-VERSION", "Warn", "Only HTTP/1.0 and HTTP/1.1 are accepted; any other version gets a 505."),
      known("COMP-METHOD-CASE", "Warn", "The method token is passed to the handler as sent."),
      known("COMP-METHOD-TRACE", "Warn", "TRACE is left to the handler."),
      known("COMP-OPTIONS-ALLOW", "Warn", "OPTIONS is left to the handler, which sets no Allow header."),
      known("COMP-TRACE-WITH-BODY", "Warn", "TRACE is left to the handler."),
      known("COMP-UNKNOWN-METHOD", "Warn", "An unknown method is passed to the handler."),
      known("COMP-VERSION-LEADING-ZEROS", "Warn", "Only HTTP/1.0 and HTTP/1.1 are accepted; any other version gets a 505."),
      known("COMP-VERSION-MISSING-MINOR", "Warn", "Only HTTP/1.0 and HTTP/1.1 are accepted; any other version gets a 505."),
      known("MAL-CHUNK-EXT-64K", "Warn", "A chunk extension under the default maximum request header size is read and discarded."),
      known("MAL-LONG-HEADER-NAME", "Warn", "The header is under the default maximum request header size."),
      known("MAL-LONG-HEADER-VALUE", "Warn", "The header is under the default maximum request header size."),
      known("MAL-LONG-METHOD", "Warn", "The request line is under the default maximum request header size."),
      known("MAL-LONG-URL", "Warn", "The request line is under the default maximum request header size."),
      known("MAL-RANGE-OVERLAPPING", "Warn", "Range requests are the handler's job."),
      known("MAL-URL-BACKSLASH", "Warn", "The path is passed to the handler as sent."),
      known("MAL-URL-OVERLONG-UTF8", "Warn", "The path is passed to the handler without decoding, so the overlong sequence never becomes a separator."),
      known("MAL-URL-PERCENT-CRLF", "Warn", "The path is passed to the handler without decoding."),
      known("MAL-URL-PERCENT-NULL", "Warn", "The path is passed to the handler without decoding."),
      known("NORM-UNDERSCORE-CL", "Warn", "A header name with an underscore is kept as its own header and never read as Content-Length."),
      known("NORM-UNDERSCORE-TE", "Warn", "A header name with an underscore is kept as its own header and never read as Transfer-Encoding."),
      known("RFC9112-3-MULTI-SP-REQUEST-LINE", "Warn", "Extra spaces in the request line are tolerated."),
      known("RFC9112-3.2-FRAGMENT-IN-TARGET", "Warn", "The path is passed to the handler as sent."),
      known("SMUG-ABSOLUTE-URI-HOST-MISMATCH", "Warn", "An absolute-form target is accepted but reaches the handler unparsed, and the Host header stays the host."),
      known("SMUG-CHUNK-BARE-SEMICOLON", "Warn", "An empty chunk extension is tolerated and the chunk boundary doesn't move."),
      known("SMUG-CL0-BODY-POISON", "Warn", "Bytes after a complete request are the start of the next request on the connection."),
      known("SMUG-EXPECT-100-CL", "Warn", "The expectation is answered with a 100 before the body is read."),
      known("SMUG-HEAD-CL-BODY", "Warn", "A body on a HEAD is read and framed like any other body."),
      known("SMUG-OPTIONS-CL-BODY", "Warn", "A body on an OPTIONS is read and framed like any other body."),
      known("SMUG-TRAILER-AUTH", "Warn", "The request is accepted and the forbidden trailer is dropped."),
      known("SMUG-TRAILER-CL", "Warn", "The request is accepted and the forbidden trailer is dropped."),
      known("SMUG-TRAILER-CONTENT-TYPE", "Warn", "The request is accepted and the forbidden trailer is dropped."),
      known("SMUG-TRAILER-HOST", "Warn", "The request is accepted and the forbidden trailer is dropped."),
      known("SMUG-TRAILER-TE", "Warn", "The request is accepted and the forbidden trailer is dropped."),
      known("SMUG-TRANSFER_ENCODING", "Warn", "A header name with an underscore is kept as its own header and never read as Transfer-Encoding.")
  );

  private static final String REPORT = """
      {
        "summary": {
          "total": 5,
          "scored": 3
        },
        "results": [
          {
            "id": "COMP-PASSES",
            "category": "Compliance",
            "verdict": "Pass",
            "rawRequest": "GET / HTTP/1.1\\r\\n\\r\\n"
          },
          {
            "id": "SMUG-FAILS",
            "category": "Smuggling",
            "verdict": "Fail",
            "statusCode": 200
          },
          {
            "id": "MAL-WARNS",
            "category": "MalformedInput",
            "verdict": "Warn"
          },
          {
            "id": "CAP-WARNS",
            "category": "Capabilities",
            "verdict": "Warn"
          },
          {
            "id": "WS-FAILS",
            "category": "WebSockets",
            "verdict": "Fail"
          }
        ]
      }
      """;

  // Suites for features the server leaves to the application: conditional requests and WebSockets.
  private static final Set<String> SKIPPED_SUITES = Set.of("Capabilities", "WebSockets");

  /**
   * Stands in for the probe: a shell command that prints a line, writes {@code report} to {@code reportPath} unless it
   * is null, and exits with {@code exitCode}.
   */
  private static List<String> fakeProbe(Path reportPath, String report, int exitCode) {
    String script = "echo 'fake probe'; ";
    if (report != null) {
      script += "printf '%s' '" + report + "' > '" + reportPath + "'; ";
    }
    return List.of("/bin/sh", "-c", script + "exit " + exitCode);
  }

  private static Map.Entry<String, Known> known(String id, String verdict, String reason) {
    return Map.entry(id, new Known(verdict, reason));
  }

  /**
   * Parses the probe's JSON report. Each result is an object whose {@code id}, {@code category} and {@code verdict}
   * members appear in that order, and the probe escapes every quote inside a string value, so the three can be matched
   * without a JSON parser. Cases in {@link #SKIPPED_SUITES} are counted but never reported as non-passing.
   */
  private static ProbeReport parseReport(String json) {
    Matcher totalMatcher = Pattern.compile("\"total\":\\s*(\\d+)").matcher(json);
    int total = totalMatcher.find() ? Integer.parseInt(totalMatcher.group(1)) : -1;

    int cases = 0;
    Map<String, String> nonPassing = new TreeMap<>();
    Matcher matcher = Pattern.compile("\"id\":\\s*\"([^\"]+)\".*?\"category\":\\s*\"([^\"]+)\".*?\"verdict\":\\s*\"([^\"]+)\"", Pattern.DOTALL)
                             .matcher(json);
    while (matcher.find()) {
      cases++;
      String verdict = matcher.group(3);
      if (!verdict.equals("Pass") && !SKIPPED_SUITES.contains(matcher.group(2))) {
        nonPassing.put(matcher.group(1), verdict);
      }
    }

    return new ProbeReport(total, cases, nonPassing);
  }

  /**
   * Runs {@code command}, which must write the probe's JSON report to {@code reportPath}, and asserts that the run is
   * one to trust and that its non-passing cases and their verdicts are exactly {@code known}.
   *
   * @return The command's output.
   */
  private static String runAndVerify(List<String> command, Path reportPath, Map<String, Known> known) throws Exception {
    // A report left by an earlier run must never stand in for this one.
    Files.deleteIfExists(reportPath);
    Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
    String output = new String(process.getInputStream().readAllBytes());
    int exitCode = process.waitFor();

    // A run that couldn't start (no Docker daemon, no image) or crashed writes no report.
    assertTrue(Files.exists(reportPath), "Http11Probe exited with [" + exitCode + "] and wrote no report at [" + reportPath + "]. Is Docker running? Output:\n" + output);
    assertEquals(exitCode, 0, "Unexpected Http11Probe exit code. Output:\n" + output);

    ProbeReport report = parseReport(Files.readString(reportPath));
    assertTrue(report.cases() > 0 && report.cases() == report.total(),
        "The Http11Probe report at [" + reportPath + "] holds [" + report.cases() + "] cases but its summary counts [" + report.total() + "]. Output:\n" + output);

    Map<String, String> expected = new TreeMap<>();
    known.forEach((id, entry) -> expected.put(id, entry.verdict()));
    assertEquals(report.nonPassing(), expected,
        "Http11Probe known non-passing set drifted. Update KNOWN_NON_PASSING in this test. Expected [" + expected + "], actual [" + report.nonPassing() + "]. " +
            "Full report at [" + reportPath + "]. Output:\n" + output);
    return output;
  }

  @DataProvider
  public Object[][] driftedKnownSets() {
    return new Object[][]{
        // A failure missing from the known set.
        {Map.of("MAL-WARNS", new Known("Warn", "allowed"))},
        // A known failure that the probe now gives a different verdict.
        {Map.of("SMUG-FAILS", new Known("Warn", "allowed"), "MAL-WARNS", new Known("Warn", "allowed"))},
        // A known failure that now passes.
        {Map.of("SMUG-FAILS", new Known("Fail", "open"), "MAL-WARNS", new Known("Warn", "allowed"),
            "COMP-PASSES", new Known("Fail", "open"))}
    };
  }

  @Test
  public void parse_report_keeps_non_passing_cases_of_supported_suites() {
    // Use case: The parsed report counts every case and keeps the verdict of each one that didn't pass, leaving out
    // the suites for features the server doesn't implement.
    ProbeReport report = parseReport(REPORT);
    assertEquals(report.total(), 5);
    assertEquals(report.cases(), 5);
    assertEquals(report.nonPassing(), Map.of("SMUG-FAILS", "Fail", "MAL-WARNS", "Warn"));
  }

  @Test
  public void run_deletes_stale_report_and_fails_without_a_new_one() throws Exception {
    // Use case: A report left by an earlier run is deleted before the run, so a run that writes no report fails
    // instead of passing on the old one.
    Path reportPath = Files.createTempDirectory("http11probe-harness").resolve("report.json");
    Files.writeString(reportPath, REPORT);

    var e = expectThrows(AssertionError.class, () -> runAndVerify(fakeProbe(reportPath, null, 0), reportPath, Map.of()));
    assertTrue(e.getMessage().contains("wrote no report"), e.getMessage());
    assertFalse(Files.exists(reportPath));
  }

  @Test(dataProvider = "driftedKnownSets")
  public void run_fails_when_results_drift_from_known_set(Map<String, Known> known) throws Exception {
    // Use case: A run whose non-passing cases or verdicts differ from the known set in either direction fails.
    Path reportPath = Files.createTempDirectory("http11probe-harness").resolve("report.json");

    var e = expectThrows(AssertionError.class, () -> runAndVerify(fakeProbe(reportPath, REPORT, 0), reportPath, known));
    assertTrue(e.getMessage().contains("known non-passing set drifted"), e.getMessage());
  }

  @Test
  public void run_fails_when_the_probe_fails() throws Exception {
    // Use case: A run that exits with an error fails even when it wrote a report with the expected results.
    Path reportPath = Files.createTempDirectory("http11probe-harness").resolve("report.json");

    var e = expectThrows(AssertionError.class,
        () -> runAndVerify(fakeProbe(reportPath, REPORT, 1), reportPath,
            Map.of("SMUG-FAILS", new Known("Fail", "open"), "MAL-WARNS", new Known("Warn", "allowed"))));
    assertTrue(e.getMessage().contains("Unexpected Http11Probe exit code"), e.getMessage());
  }

  @Test
  public void run_fails_when_the_report_is_incomplete() throws Exception {
    // Use case: A report holding fewer cases than its own summary counts fails the run, so a truncated or reshaped
    // report can't pass.
    Path reportPath = Files.createTempDirectory("http11probe-harness").resolve("report.json");
    String report = """
        {
          "summary": {
            "total": 2
          },
          "results": [
            {
              "id": "COMP-PASSES",
              "category": "Compliance",
              "verdict": "Pass"
            }
          ]
        }
        """;

    var e = expectThrows(AssertionError.class, () -> runAndVerify(fakeProbe(reportPath, report, 0), reportPath, Map.of()));
    assertTrue(e.getMessage().contains("summary counts"), e.getMessage());
  }

  @Test(groups = "http11probe")
  public void run_http11probe() throws Exception {
    // Use case: Against a server with the default configuration, the conformance suite reports exactly the known
    // non-passing cases.
    if (!Files.exists(IMAGE_FILE)) {
      throw new SkipException("Http11Probe image not built, [" + IMAGE_FILE + "] is missing — run tools/install-http11probe.sh");
    }

    // The container reaches the server through the host's gateway, so the listener binds every interface.
    try (var server = new HTTPServer().withHandler(HTTP11ProbeRunner::handle).withListener(new HTTPListenerConfiguration(0)).start()) {
      Path directory = Files.createDirectories(Path.of("build/http11probe")).toAbsolutePath();
      List<String> command = List.of(
          "docker", "run", "--rm",
          "--add-host", "host.docker.internal:host-gateway",
          "--volume", directory + ":/out",
          Files.readString(IMAGE_FILE).strip(),
          "--host", "host.docker.internal",
          "--port", String.valueOf(server.getActualPort()),
          "--output", "/out/report.json"
      );
      System.out.println(runAndVerify(command, directory.resolve("report.json"), KNOWN_NON_PASSING));
    }
  }

  @Test
  public void run_passes_when_results_match_known_set() throws Exception {
    // Use case: A run whose non-passing cases and verdicts are exactly the known set passes and returns the probe's
    // output.
    Path reportPath = Files.createTempDirectory("http11probe-harness").resolve("report.json");

    String output = runAndVerify(fakeProbe(reportPath, REPORT, 0), reportPath,
        Map.of("SMUG-FAILS", new Known("Fail", "open"), "MAL-WARNS", new Known("Warn", "allowed")));
    assertEquals(output, "fake probe\n");
  }

  /**
   * A case that is known not to pass.
   *
   * @param verdict The verdict the probe gives it.
   * @param reason  Why the verdict is accepted.
   */
  private record Known(String verdict, String reason) {
  }

  private record ProbeReport(int total, int cases, Map<String, String> nonPassing) {
  }
}
