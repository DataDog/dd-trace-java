package datadog.config;

/** How the value of a key is picked from the configuration sources. */
public enum Resolution {
  /**
   * The highest-precedence source that sets the key to a valid value gives the value: invalid
   * values are skipped. When no source gives a valid value, the key reads as its default.
   */
  FIRST,
  /** Like {@link #FIRST}, but sources that set the key to a blank value are skipped. */
  FIRST_NOT_BLANK,
  /**
   * The maps of every source are merged, the highest-precedence source winning for each entry. A
   * source whose value is invalid contributes nothing. Only applies to map values.
   */
  MERGE
}
