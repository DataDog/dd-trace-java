package datadog.trace.api.telemetry;

/**
 * Value of the {@code block} tag of the {@code rasp.rule.match} telemetry metric, as defined by the
 * RFC (APPSEC-71331).
 *
 * <p>{@link #IRRELEVANT} and the parse-failure {@link #FAILURE} are decided in {@code WAFModule} at
 * match time. For a blocking match, {@link #SUCCESS} or {@link #FAILURE} comes from the commit
 * attempt of the {@code BlockResponseFunction} (a commit that throws is a {@link #FAILURE}), even
 * when the commit itself ends the request and closes its context before returning. If no commit
 * attempt has started by the time the request context closes (no {@code BlockResponseFunction}),
 * the outcome is {@link #FAILURE}.
 */
public enum RaspBlockOutcome {
  /**
   * The rule required blocking and the blocking response was committed. Optimistic for asynchronous
   * {@code BlockResponseFunction}s, where a commit only means the response was scheduled.
   */
  SUCCESS("success"),
  /**
   * The rule required blocking but no blocking response was committed, including a blocking action
   * that could not be parsed and a block with no commit attempt.
   */
  FAILURE("failure"),
  /**
   * The rule did not require blocking.
   */
  IRRELEVANT("irrelevant");
  private static final int numValues = RaspBlockOutcome.values().length;
  public final String tagValue;

  RaspBlockOutcome(final String tagValue) {
    this.tagValue = tagValue;
  }

  public static int getNumValues() {
    return numValues;
  }
}
