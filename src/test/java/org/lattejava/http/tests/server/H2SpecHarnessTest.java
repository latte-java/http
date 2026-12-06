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
 * Boots a minimal h2c server on a random port and runs h2spec against it. Marked with the "h2spec" group so it can be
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
  // Specific descriptions can be found in build/h2spec-report.xml after a real run.
  private static final Set<String> KNOWN_FAILING_SECTIONS = Set.of();

  @Test(groups = "h2spec")
  public void run_h2spec() throws Exception {
    if (!Files.isExecutable(H2SPEC_BIN)) {
      throw new SkipException("h2spec not installed at [" + H2SPEC_BIN + "] — run tools/install-h2spec.sh");
    }

    HTTPHandler handler = (req, res) -> {
      res.setStatus(200);
      try (var os = res.getOutputStream()) {
        os.write("ok".getBytes());
      }
    };

    var listener = new HTTPListenerConfiguration(InetAddress.getLoopbackAddress(), 0).withSniffProtocolVersion(true);
    try (var server = makeServer("http", handler, listener).start()) {
      int port = server.getActualPort();
      Path reportPath = Path.of("build/h2spec-report.xml");
      // A report left by an earlier run must never stand in for this one.
      Files.deleteIfExists(reportPath);
      var pb = new ProcessBuilder(
          H2SPEC_BIN.toString(),
          "-h", "127.0.0.1",
          "-p", String.valueOf(port),
          "--strict",
          "--junit-report", reportPath.toString()
      );
      pb.redirectErrorStream(true);
      Process p = pb.start();
      String output = new String(p.getInputStream().readAllBytes());
      int exitCode = p.waitFor();

      Files.writeString(Path.of("build/h2spec-output.txt"), output);
      System.out.println(output);

      // A crashed run writes no report, or an empty one.
      assertTrue(Files.exists(reportPath), "h2spec exited with [" + exitCode + "] and wrote no report at [" + reportPath + "]. Output:\n" + output);
      H2SpecReport report = parseReport(Files.readString(reportPath));
      assertTrue(report.testCases() > 0, "h2spec exited with [" + exitCode + "] and its report has no test cases. Output:\n" + output);

      // Extract the section identifiers (e.g. "6.5.3") for every failing test from the JUnit report.
      Set<String> actualFailingSections = report.failingSections();
      assertEquals(actualFailingSections, KNOWN_FAILING_SECTIONS,
          "h2spec known-failure set drifted. Update KNOWN_FAILING_SECTIONS in this test AND the bug ledger in docs/design/2026-05-05-HTTP2.md. " +
              "Expected [" + KNOWN_FAILING_SECTIONS + "], actual [" + actualFailingSections + "]. " +
              "Full report at [" + reportPath + "].");

      // h2spec exits 0 when every test passes and 1 when any fails. Anything else, or a code that disagrees with the
      // report, means the run itself went wrong.
      int expectedExitCode = actualFailingSections.isEmpty() ? 0 : 1;
      assertEquals(exitCode, expectedExitCode, "Unexpected h2spec exit code. Output:\n" + output);
    }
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
