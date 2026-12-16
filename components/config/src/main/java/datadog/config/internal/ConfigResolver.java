package datadog.config.internal;

import static datadog.config.ConfigOrigin.CALCULATED;
import static datadog.config.ConfigOrigin.DEFAULT;
import static datadog.config.Resolution.FIRST_NOT_BLANK;
import static datadog.config.Resolution.MERGE;
import static java.util.Collections.emptyMap;
import static java.util.Collections.unmodifiableList;
import static java.util.Collections.unmodifiableMap;
import static java.util.Collections.unmodifiableSet;

import datadog.config.ConfigDiagnostics;
import datadog.config.ConfigOrigin;
import datadog.config.ConfigReporter;
import datadog.config.source.ConfigSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nullable;

/**
 * Resolves keys against an ordered list of sources, and reports them to telemetry and diagnostics.
 *
 * <p>Inside one source, the declaration name of a key is looked up first, then its aliases in
 * order. Across sources, the {@linkplain KeySpec#resolution() resolution mode} of the key picks the
 * value: the highest-precedence source that sets the key to a valid value gives it. A value that
 * does not convert, whatever its type, is skipped and reported to diagnostics, and the next
 * lower-precedence source is consulted. When no source gives a valid value, the key reads as its
 * default. A key that merges maps reads every source instead, and a value that does not convert
 * contributes nothing.
 *
 * <p>The candidates of a key, the raw values of the sources that set it, are read once per
 * declaration name and cached, never with a default. The first resolution of a name reports it to
 * telemetry and diagnostics: the default with sequence id 1, or an empty map if a key that merges
 * maps has none, then each candidate, invalid ones included, from the lowest to the highest
 * precedence source, with a sequence id that grows per source. When a source sets the key, the
 * value in use is then reported again with the highest sequence id: the first valid value with the
 * origin of its source, or, if no value is valid or every value is blank, the default with origin
 * {@link ConfigOrigin#DEFAULT}. A key that merges maps reports instead the entries of each
 * candidate that gives some, then, if one does, the merged map with the highest sequence id and the
 * origin of its only contributor, or {@link ConfigOrigin#CALCULATED} if several sources contribute.
 * Later resolutions of the name, even with another default, report nothing.
 *
 * <p>Resolvers are thread-safe. Resolution is deterministic, so concurrent resolutions of a name
 * return the same value, and only one of them reports it.
 */
public final class ConfigResolver {
  private static final int DEFAULT_SEQ_ID = 1;
  private static final int FIRST_SOURCE_SEQ_ID = DEFAULT_SEQ_ID + 1;
  private static final Candidate[] NO_CANDIDATES = new Candidate[0];

  private final ConfigSource[] sources;
  private final ConfigReporter reporter;
  private final ConfigDiagnostics diagnostics;
  private final ConcurrentHashMap<String, Candidate[]> candidates = new ConcurrentHashMap<>();

  /**
   * Creates a resolver.
   *
   * @param sources the sources, highest precedence first
   * @param reporter the receiver of configuration telemetry
   * @param diagnostics the receiver of invalid values
   */
  public ConfigResolver(
      List<ConfigSource> sources, ConfigReporter reporter, ConfigDiagnostics diagnostics) {
    this.sources = sources.toArray(new ConfigSource[0]);
    this.reporter = reporter;
    this.diagnostics = diagnostics;
  }

  /**
   * Resolves a key, with its declared default.
   *
   * @param spec the spec of the key
   * @param <T> the type of the value of the key
   * @return the value of the key, or its declared default if no source sets it to a valid value
   */
  @Nullable
  public <T> T resolve(KeySpec<T> spec) {
    return resolve(spec, spec.defaultValue());
  }

  /**
   * Resolves a key with a default of this call, which replaces the declared one, as key families
   * do.
   *
   * @param spec the spec of the key
   * @param defaultValue the default of this call
   * @param <T> the type of the value of the key
   * @return the value of the key, or {@code defaultValue} if no source sets it to a valid value
   */
  @Nullable
  public <T> T resolve(KeySpec<T> spec, @Nullable T defaultValue) {
    Candidate[] cached = this.candidates.get(spec.name());
    boolean report = false;
    if (cached == null) {
      Candidate[] scanned = scan(spec);
      cached = this.candidates.putIfAbsent(spec.name(), scanned);
      if (cached == null) {
        cached = scanned;
        report = true;
      }
    }
    if (report) {
      Object reported =
          defaultValue == null && spec.resolution() == MERGE ? emptyMap() : defaultValue;
      report(spec, reported, DEFAULT, DEFAULT_SEQ_ID, null);
    }
    return spec.resolution() == MERGE
        ? resolveMerge(spec, cached, defaultValue, report)
        : resolveFirst(spec, cached, defaultValue, report);
  }

  /**
   * Returns views of the raw values of the keys this resolver resolved: one source per source of
   * this resolver, in the same order and with the same origin and configuration id, which gives the
   * keys this resolver resolved under their declaration names. The views follow the keys this
   * resolver resolves later, and hold no reference to its sources. A resolver over the views
   * resolves and reports these keys as this one does.
   *
   * @return the unmodifiable views, highest precedence first
   */
  public List<ConfigSource> resolvedValues() {
    List<ConfigSource> views = new ArrayList<>(this.sources.length);
    for (int i = 0; i < this.sources.length; i++) {
      ConfigSource source = this.sources[i];
      views.add(new ResolvedSource(this.candidates, seqId(i), source.origin(), source.configId()));
    }
    return unmodifiableList(views);
  }

  /**
   * Returns a view of the declaration names of the keys this resolver resolved, which follows the
   * keys it resolves later.
   *
   * @return the unmodifiable view of the names
   */
  public Set<String> resolvedNames() {
    return unmodifiableSet(this.candidates.keySet());
  }

  /** Reads the candidates of a key from the sources, highest precedence first. */
  private Candidate[] scan(KeySpec<?> spec) {
    List<Candidate> scanned = null;
    for (int i = 0; i < this.sources.length; i++) {
      ConfigSource source = this.sources[i];
      String value = lookup(source, spec);
      if (value != null) {
        if (scanned == null) {
          scanned = new ArrayList<>();
        }
        scanned.add(new Candidate(value, source.origin(), source.configId(), seqId(i)));
      }
    }
    return scanned == null ? NO_CANDIDATES : scanned.toArray(NO_CANDIDATES);
  }

  /** Returns the sequence id of the candidates of a source. */
  private int seqId(int sourceIndex) {
    return FIRST_SOURCE_SEQ_ID + this.sources.length - 1 - sourceIndex;
  }

  @Nullable
  private static String lookup(ConfigSource source, KeySpec<?> spec) {
    String value = source.get(spec.name());
    if (value != null) {
      return value;
    }
    for (String alias : spec.aliases()) {
      value = source.get(alias);
      if (value != null) {
        return value;
      }
    }
    return null;
  }

  @Nullable
  private <T> T resolveFirst(
      KeySpec<T> spec, Candidate[] candidates, @Nullable T defaultValue, boolean report) {
    if (report) {
      for (int i = candidates.length - 1; i >= 0; i--) {
        Candidate candidate = candidates[i];
        report(spec, candidate.value, candidate.origin, candidate.seqId, candidate.configId);
      }
    }
    Conversion<T> conversion = spec.conversion();
    boolean skipBlank = spec.resolution() == FIRST_NOT_BLANK || conversion.blankIsUnset();
    for (Candidate candidate : candidates) {
      if (skipBlank && candidate.value.trim().isEmpty()) {
        continue;
      }
      T value = null;
      RuntimeException failure = null;
      try {
        value = conversion.convert(candidate.value);
      } catch (RuntimeException e) {
        failure = e;
      }
      if (value != null) {
        return use(spec, value, candidate.origin, candidate.configId, report);
      }
      if (report) {
        this.diagnostics.invalidValue(
            spec.name(), candidate.value, candidate.origin, failure, spec.sensitive());
      }
    }
    return candidates.length == 0 ? defaultValue : use(spec, defaultValue, DEFAULT, null, report);
  }

  @SuppressWarnings("unchecked")
  @Nullable
  private <T> T resolveMerge(
      KeySpec<T> spec, Candidate[] candidates, @Nullable T defaultValue, boolean report) {
    MapFormat format = spec.conversion().mapFormat();
    if (format == null) {
      throw new IllegalStateException("Key " + spec.name() + " cannot be merged");
    }
    Map<String, String> merged = format.newMergedMap();
    Candidate contributor = null;
    boolean calculated = false;
    for (int i = candidates.length - 1; i >= 0; i--) {
      Candidate candidate = candidates[i];
      Map<String, String> entries;
      try {
        entries = format.parse(candidate.value);
      } catch (RuntimeException e) {
        if (report) {
          this.diagnostics.invalidValue(
              spec.name(), candidate.value, candidate.origin, e, spec.sensitive());
        }
        continue;
      }
      if (entries.isEmpty()) {
        continue;
      }
      if (report) {
        report(
            spec, unmodifiableMap(entries), candidate.origin, candidate.seqId, candidate.configId);
      }
      merged.putAll(entries);
      calculated = contributor != null;
      contributor = candidate;
    }
    if (contributor == null) {
      return defaultValue;
    }
    return (T)
        use(
            spec,
            unmodifiableMap(merged),
            calculated ? CALCULATED : contributor.origin,
            calculated ? null : contributor.configId,
            report);
  }

  /** Returns the value in use, reported again with the highest sequence id. */
  @Nullable
  private <V> V use(
      KeySpec<?> spec,
      @Nullable V value,
      ConfigOrigin origin,
      @Nullable String configId,
      boolean report) {
    if (report) {
      report(spec, value, origin, FIRST_SOURCE_SEQ_ID + this.sources.length, configId);
    }
    return value;
  }

  private void report(
      KeySpec<?> spec,
      @Nullable Object value,
      ConfigOrigin origin,
      int seqId,
      @Nullable String configId) {
    this.reporter.report(spec.name(), value, origin, seqId, configId, spec.sensitive());
  }

  /** A view of the raw values that one source gave the keys a resolver resolved. */
  private static final class ResolvedSource implements ConfigSource {
    private final Map<String, Candidate[]> candidates;
    private final int seqId;
    private final ConfigOrigin origin;
    @Nullable private final String configId;

    ResolvedSource(
        Map<String, Candidate[]> candidates,
        int seqId,
        ConfigOrigin origin,
        @Nullable String configId) {
      this.candidates = candidates;
      this.seqId = seqId;
      this.origin = origin;
      this.configId = configId;
    }

    @Nullable
    @Override
    public String get(String name) {
      Candidate[] candidates = this.candidates.get(name);
      if (candidates != null) {
        for (Candidate candidate : candidates) {
          if (candidate.seqId == this.seqId) {
            return candidate.value;
          }
        }
      }
      return null;
    }

    @Override
    public ConfigOrigin origin() {
      return this.origin;
    }

    @Nullable
    @Override
    public String configId() {
      return this.configId;
    }
  }

  /** The raw value of a key in one source. */
  private static final class Candidate {
    final String value;
    final ConfigOrigin origin;
    @Nullable final String configId;
    final int seqId;

    Candidate(String value, ConfigOrigin origin, @Nullable String configId, int seqId) {
      this.value = value;
      this.origin = origin;
      this.configId = configId;
      this.seqId = seqId;
    }
  }
}
