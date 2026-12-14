package datadog.smoketest;

import datadog.trace.civisibility.CiVisibilityTableTestConverters;
import java.util.List;
import org.junit.jupiter.api.condition.DisabledIf;
import org.tabletest.junit.TableTest;
import org.tabletest.junit.TypeConverterSources;

@DisabledIf(
    value = "datadog.environment.JavaVirtualMachine#isIbm8",
    disabledReason = "IBM8 has flaky AES-GCM TLS failures when downloading Maven artifacts")
@TypeConverterSources(CiVisibilityTableTestConverters.class)
class MavenSmokeTest extends AbstractMavenSmokeTest {

  @TableTest({
    MAVEN_RUN_COLUMNS,
    "succeed-base               | test_successful_maven_run                         | {3.5.4, 3.6.3, 3.8.8, 3.9.9} | 5              | 1                 | true          | true          | false        | true           | []                                                               | 8                      ",
    "succeed-builtin-coverage   | test_successful_maven_run_builtin_coverage        | 3.9.9                        | 5              | 1                 | true          | true          | false        | false          | []                                                               | 8                      ",
    "succeed-jacoco-argline     | test_successful_maven_run_with_jacoco_and_argline | 3.9.9                        | 5              | 1                 | true          | true          | false        | true           | []                                                               | 8                      ",
    "succeed-cucumber           | test_successful_maven_run_with_cucumber           | 3.9.9                        | 4              | 1                 | true          | false         | false        | true           | []                                                               | 8                      ",
    "failed-flaky-retries       | test_failed_maven_run_flaky_retries               | 3.9.9                        | 8              | 5                 | false         | false         | true         | true           | []                                                               | 8                      ",
    "succeed-arg-line-property  | test_successful_maven_run_with_arg_line_property  | 3.9.9                        | 4              | 0                 | true          | false         | false        | false          | [\"-DargLine='-Dmy-custom-property=provided-via-command-line'\"] | 8                      ",
    "succeed-multi-forks-j8     | test_successful_maven_run_multiple_forks          | 3.9.9                        | 5              | 1                 | true          | true          | false        | true           | []                                                               | 8                      ",
    "succeed-multi-forks-j17    | test_successful_maven_run_multiple_forks          | latest                       | 5              | 1                 | true          | true          | false        | true           | []                                                               | 17                     "
  })
  void testMavenRun(
      String projectName,
      String mavenVersion,
      int expectedEvents,
      int expectedCoverages,
      boolean expectSuccess,
      boolean testsSkipping,
      boolean flakyRetries,
      boolean jacocoCoverage,
      List<String> commandLineParams,
      int minSupportedJavaVersion)
      throws Exception {
    verifyMavenRun(
        projectName,
        mavenVersion,
        expectedEvents,
        expectedCoverages,
        expectSuccess,
        testsSkipping,
        flakyRetries,
        jacocoCoverage,
        commandLineParams,
        minSupportedJavaVersion);
  }
}
