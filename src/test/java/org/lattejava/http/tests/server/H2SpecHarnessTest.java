/*
 * Copyright (c) 2026 The Latte Project
 * SPDX-License-Identifier: MIT
 */
package org.lattejava.http.tests.server;

import module java.base;
import module org.lattejava.http;
import module org.testng;

import java.nio.file.Files;
import java.security.cert.Certificate;

import static org.testng.Assert.*;

/**
 * Boots a minimal server on a random port and runs h2spec against it, once over h2c prior knowledge and once over TLS. Marked with the "h2spec" group so it can be
 * excluded from the normal {@code latte test} run; included by the {@code int-h2spec} target.
 *
 * @author Daniel DeGroff
 */
public class H2SpecHarnessTest extends BaseTest {
  private static final Path H2SPEC_BIN = Path.of("build/h2spec");

  // Known failures as of 2026-07-06 — see docs/design/2026-05-05-HTTP2.md §"Bug ledger". Pinning the exact set so that:
  //   - Any drift (a new failure or a fixed test that newly passes) breaks this assertion and forces an
  //     intentional update to both this set AND 2026-05-05-HTTP2.md's bug ledger.
  //   - Adversarial regressions on tests we currently pass also fail loudly.
  // Each entry is the section name as it appears in h2spec's JUnit report. Pattern is "<section> / <description>".
  // Specific descriptions can be found in build/h2spec-report-<scheme>.xml after a real run.
  private static final Set<String> KNOWN_FAILING_SECTIONS = Set.of();

  private static final String FAILING_REPORT = """
      <testsuites>
        <testsuite name="3.5. HTTP/2 Connection Preface" tests="1">
          <testcase name="passes"></testcase>
        </testsuite>
        <testsuite name="4.2. Frame Size" tests="1">
          <testcase name="fails"><failure>bad</failure></testcase>
        </testsuite>
      </testsuites>
      """;

  private static final String PASSING_REPORT = """
      <testsuites>
        <testsuite name="3.5. HTTP/2 Connection Preface" tests="1">
          <testcase name="passes"></testcase>
        </testsuite>
      </testsuites>
      """;

  @DataProvider
  public Object[][] transports() {
    return new Object[][]{
        {"http"},
        {"https"}
    };
  }

  @Test(groups = "h2spec", dataProvider = "transports")
  public void run_h2spec(String scheme) throws Exception {
    // Use case: The server passes every h2spec case, none skipped, over cleartext prior knowledge and over TLS with
    // ALPN.
    if (!Files.isExecutable(H2SPEC_BIN)) {
      throw new SkipException("h2spec not installed at [" + H2SPEC_BIN + "] — run tools/install-h2spec.sh");
    }

    // The handler reads the request to its end before it responds. Several cases open a request, leave it unfinished
    // and send an invalid frame on it. A response sent before that frame arrives ends the stream with
    // RST_STREAM(NO_ERROR) (RFC 9113 section 8.1), and the late frame is then discarded (section 5.1), so the case would
    // pass or fail on timing.
    //
    // h2spec skips the negative-window case of section 6.9.2 unless the response body is at least 5 bytes.
    HTTPHandler handler = (req, res) -> {
      req.getInputStream().readAllBytes();
      res.setStatus(200);
      try (var os = res.getOutputStream()) {
        os.write("h2spec".getBytes());
      }
    };

    boolean tls = scheme.equals("https");
    if (tls && certificate == null) {
      // The suite-level certificate setup doesn't run when only this test's group is selected.
      setupCertificates();
    }
    InetAddress loopback = InetAddress.getLoopbackAddress();
    var listener = tls
        ? new HTTPListenerConfiguration(loopback, 0, new Certificate[]{certificate, intermediateCertificate}, keyPair.getPrivate())
        : new HTTPListenerConfiguration(loopback, 0).withSniffProtocolVersion(true);
    try (var server = makeServer(scheme, handler, listener).start()) {
      int port = server.getActualPort();
      Path reportPath = Path.of("build/h2spec-report-" + scheme + ".xml");
      List<String> command = new ArrayList<>(List.of(
          H2SPEC_BIN.toString(),
          "-h", "127.0.0.1",
          "-p", String.valueOf(port),
          "--strict",
          "--junit-report", reportPath.toString()
      ));
      if (tls) {
        // The certificate is self-signed, so h2spec is told not to verify it.
        command.addAll(List.of("-t", "-k"));
      }

      String output = runAndVerify(command, reportPath, Path.of("build/h2spec-output-" + scheme + ".txt"), KNOWN_FAILING_SECTIONS);
      System.out.println(output);
      assertTrue(output.contains(", 0 skipped,"), "h2spec skipped test cases. Output:\n" + output);
    }
  }

  @Test
  public void run_passes_when_report_and_exit_code_agree() throws Exception {
    // Use case: A run whose report has no failing sections and whose exit code says so passes, and its output is
    // saved.
    Path directory = Files.createTempDirectory("h2spec-harness");
    Path reportPath = directory.resolve("report.xml");
    Path outputPath = directory.resolve("output.txt");

    String output = runAndVerify(fakeH2Spec(reportPath, PASSING_REPORT, 0), reportPath, outputPath, Set.of());
    assertEquals(output, "fake h2spec\n");
    assertEquals(Files.readString(outputPath), "fake h2spec\n");
  }

  @Test
  public void run_passes_when_failures_match_known_set() throws Exception {
    // Use case: A run whose failing sections are exactly the known set, with the exit code h2spec uses for failures,
    // passes.
    Path directory = Files.createTempDirectory("h2spec-harness");
    Path reportPath = directory.resolve("report.xml");

    runAndVerify(fakeH2Spec(reportPath, FAILING_REPORT, 1), reportPath, directory.resolve("output.txt"), Set.of("4.2"));
  }

  @Test
  public void run_fails_when_failures_drift_from_known_set() throws Exception {
    // Use case: A failing section missing from the known set fails the run, and so does a known section that now
    // passes.
    Path directory = Files.createTempDirectory("h2spec-harness");
    Path reportPath = directory.resolve("report.xml");
    Path outputPath = directory.resolve("output.txt");

    // A new failure.
    var e = expectThrows(AssertionError.class,
        () -> runAndVerify(fakeH2Spec(reportPath, FAILING_REPORT, 1), reportPath, outputPath, Set.of()));
    assertTrue(e.getMessage().contains("known-failure set drifted"), e.getMessage());

    // A known failure that no longer fails.
    e = expectThrows(AssertionError.class,
        () -> runAndVerify(fakeH2Spec(reportPath, PASSING_REPORT, 0), reportPath, outputPath, Set.of("4.2")));
    assertTrue(e.getMessage().contains("known-failure set drifted"), e.getMessage());
  }

  @Test
  public void run_deletes_stale_report_and_fails_without_a_new_one() throws Exception {
    // Use case: A report left by an earlier run is deleted before the run, so a run that writes no report fails
    // instead of passing on the old one.
    Path directory = Files.createTempDirectory("h2spec-harness");
    Path reportPath = directory.resolve("report.xml");
    Files.writeString(reportPath, PASSING_REPORT);

    var e = expectThrows(AssertionError.class,
        () -> runAndVerify(fakeH2Spec(reportPath, null, 0), reportPath, directory.resolve("output.txt"), Set.of()));
    assertTrue(e.getMessage().contains("wrote no report"), e.getMessage());
    assertFalse(Files.exists(reportPath));
  }

  @Test
  public void run_fails_when_report_has_no_test_cases() throws Exception {
    // Use case: A run that writes a report with no test cases fails even though its exit code reports success.
    Path directory = Files.createTempDirectory("h2spec-harness");
    Path reportPath = directory.resolve("report.xml");

    var e = expectThrows(AssertionError.class,
        () -> runAndVerify(fakeH2Spec(reportPath, "<testsuites></testsuites>", 0), reportPath,
            directory.resolve("output.txt"), Set.of()));
    assertTrue(e.getMessage().contains("has no test cases"), e.getMessage());
  }

  @DataProvider
  public Object[][] disagreeingExitCodes() {
    return new Object[][]{
        // Every test passed but the exit code reports failures.
        {PASSING_REPORT, Set.of(), 1},
        // The known failures are reported but the exit code reports success.
        {FAILING_REPORT, Set.of("4.2"), 0},
        // An exit code h2spec never uses for a completed run.
        {PASSING_REPORT, Set.of(), 2}
    };
  }

  @Test(dataProvider = "disagreeingExitCodes")
  public void run_fails_when_exit_code_disagrees_with_report(String report, Set<String> knownFailingSections,
                                                             int exitCode) throws Exception {
    // Use case: A run whose exit code doesn't match what its report says fails, even when the failing sections are the
    // expected ones.
    Path directory = Files.createTempDirectory("h2spec-harness");
    Path reportPath = directory.resolve("report.xml");

    var e = expectThrows(AssertionError.class,
        () -> runAndVerify(fakeH2Spec(reportPath, report, exitCode), reportPath, directory.resolve("output.txt"),
            knownFailingSections));
    assertTrue(e.getMessage().contains("Unexpected h2spec exit code"), e.getMessage());
  }

  @Test
  public void parse_report_counts_failures_and_errors() {
    // Use case: Sections with a failing or erroring test case are both reported as failing, and passing sections are not.
    String xml = """
        <testsuites>
          <testsuite name="3.5. HTTP/2 Connection Preface" tests="1">
            <testcase name="passes"></testcase>
          </testsuite>
          <testsuite name="4.2. Frame Size" tests="1">
            <testcase name="fails"><failure>bad</failure></testcase>
          </testsuite>
          <testsuite name="6.5.3. Settings Synchronization" tests="1">
            <testcase name="errors"><error>timeout</error></testcase>
          </testsuite>
        </testsuites>
        """;
    H2SpecReport report = parseReport(xml);
    assertEquals(report.testCases(), 3);
    assertEquals(report.failingSections(), Set.of("4.2", "6.5.3"));
  }

  @Test
  public void parse_report_without_test_cases() {
    // Use case: A report with no test cases is recognized as empty so a crashed run can't pass.
    H2SpecReport report = parseReport("<testsuites></testsuites>");
    assertEquals(report.testCases(), 0);
    assertEquals(report.failingSections(), Set.of());
  }

  /**
   * Stands in for the h2spec binary: a shell command that prints a line, writes {@code report} to {@code reportPath}
   * unless it is null, and exits with {@code exitCode}.
   */
  private static List<String> fakeH2Spec(Path reportPath, String report, int exitCode) {
    String script = "echo 'fake h2spec'; ";
    if (report != null) {
      script += "printf '%s' '" + report + "' > '" + reportPath + "'; ";
    }
    return List.of("/bin/sh", "-c", script + "exit " + exitCode);
  }

  /**
   * Runs {@code command}, which must write a JUnit report to {@code reportPath}, saves its output to
   * {@code outputPath}, and asserts that the run is one to trust: it wrote a fresh report with test cases in it, its
   * failing sections are exactly {@code knownFailingSections}, and its exit code agrees with the report.
   *
   * @return The command's output.
   */
  private static String runAndVerify(List<String> command, Path reportPath, Path outputPath,
                                     Set<String> knownFailingSections) throws Exception {
    // A report left by an earlier run must never stand in for this one.
    Files.deleteIfExists(reportPath);
    var pb = new ProcessBuilder(command);
    pb.redirectErrorStream(true);
    Process p = pb.start();
    String output = new String(p.getInputStream().readAllBytes());
    int exitCode = p.waitFor();

    Files.writeString(outputPath, output);

    // A crashed run writes no report, or an empty one.
    assertTrue(Files.exists(reportPath), "h2spec exited with [" + exitCode + "] and wrote no report at [" + reportPath + "]. Output:\n" + output);
    H2SpecReport report = parseReport(Files.readString(reportPath));
    assertTrue(report.testCases() > 0, "h2spec exited with [" + exitCode + "] and its report has no test cases. Output:\n" + output);

    // Extract the section identifiers (e.g. "6.5.3") for every failing test from the JUnit report.
    Set<String> actualFailingSections = report.failingSections();
    assertEquals(actualFailingSections, knownFailingSections,
        "h2spec known-failure set drifted. Update KNOWN_FAILING_SECTIONS in this test AND the bug ledger in docs/design/2026-05-05-HTTP2.md. " +
            "Expected [" + knownFailingSections + "], actual [" + actualFailingSections + "]. " +
            "Full report at [" + reportPath + "].");

    // h2spec exits 0 when every test passes and 1 when any fails. Anything else, or a code that disagrees with the
    // report, means the run itself went wrong.
    int expectedExitCode = actualFailingSections.isEmpty() ? 0 : 1;
    assertEquals(exitCode, expectedExitCode, "Unexpected h2spec exit code. Output:\n" + output);
    return output;
  }

  /**
   * Parses h2spec's JUnit XML and returns the number of test cases plus the set of failing section identifiers (e.g.
   * "6.5.3"). The h2spec JUnit report puts each section name in the {@code <testsuite name="...">} element and
   * individual test cases under that suite with optional {@code <failure>} or {@code <error>} children. We collect the
   * section names that have any failing or erroring case.
   */
  private static H2SpecReport parseReport(String xml) {
    int testCases = 0;
    Matcher testCaseMatcher = Pattern.compile("<testcase[\\s>]").matcher(xml);
    while (testCaseMatcher.find()) {
      testCases++;
    }

    Set<String> failingSections = new TreeSet<>();
    // h2spec output groups testcases under <testsuite name="..."> blocks. A failing testcase contains a <failure ...
    // or <error ... element. We pair each <testsuite> with whether any testcase before the next </testsuite> has one.
    // The section identifier we record is the leading "x.y.z" prefix of the suite name.
    Matcher suiteMatcher = Pattern.compile("<testsuite\\s[^>]*name=\"([^\"]+)\"[^>]*>(.*?)</testsuite>", Pattern.DOTALL).matcher(xml);
    while (suiteMatcher.find()) {
      String name = suiteMatcher.group(1);
      String body = suiteMatcher.group(2);
      if (!body.contains("<failure") && !body.contains("<error")) {
        continue;
      }
      // Extract leading section number (e.g. "6.5.3" from "6.5.3. Settings Synchronization").
      Matcher sectionMatcher = Pattern.compile("^(\\d+(?:\\.\\d+)*)").matcher(name);
      if (sectionMatcher.find()) {
        failingSections.add(sectionMatcher.group(1));
      } else {
        failingSections.add(name);
      }
    }
    return new H2SpecReport(testCases, failingSections);
  }

  private record H2SpecReport(int testCases, Set<String> failingSections) {
  }
}
