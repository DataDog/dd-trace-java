package org.example;

/**
 * Isolates Karate's report writing and directory backups between test workers.
 */
public final class KarateReports {
  public static final String OUTPUT_DIRECTORY =
      "build/karate-output/" + System.getProperty("org.gradle.test.worker", "standalone");

  private KarateReports() {
  }
}
