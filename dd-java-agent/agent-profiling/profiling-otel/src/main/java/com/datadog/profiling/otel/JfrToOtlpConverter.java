package com.datadog.profiling.otel;

import com.datadog.profiling.otel.jfr.ExecutionSample;
import com.datadog.profiling.otel.jfr.JavaMonitorEnter;
import com.datadog.profiling.otel.jfr.JavaMonitorWait;
import com.datadog.profiling.otel.jfr.JdkCPUTimeSample;
import com.datadog.profiling.otel.jfr.JdkExecutionSample;
import com.datadog.profiling.otel.jfr.JdkNativeMethodSample;
import com.datadog.profiling.otel.jfr.JfrClass;
import com.datadog.profiling.otel.jfr.JfrMethod;
import com.datadog.profiling.otel.jfr.JfrStackFrame;
import com.datadog.profiling.otel.jfr.JfrStackTrace;
import com.datadog.profiling.otel.jfr.MethodSample;
import com.datadog.profiling.otel.jfr.ObjectSample;
import com.datadog.profiling.otel.proto.OtlpProtoFields;
import com.datadog.profiling.otel.proto.OtlpResourceAttributes;
import com.datadog.profiling.otel.proto.ProtobufEncoder;
import com.datadog.profiling.otel.proto.dictionary.AttributeTable;
import com.datadog.profiling.otel.proto.dictionary.FunctionTable;
import com.datadog.profiling.otel.proto.dictionary.LinkTable;
import com.datadog.profiling.otel.proto.dictionary.LocationTable;
import com.datadog.profiling.otel.proto.dictionary.StackTable;
import com.datadog.profiling.otel.proto.dictionary.StringTable;
import datadog.json.JsonWriter;
import datadog.trace.api.profiling.RecordingData;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import io.jafar.parser.api.Control;
import io.jafar.parser.api.ParsingContext;
import io.jafar.parser.api.TypedJafarParser;
import io.jafar.parser.impl.ParsingContextImpl;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class JfrToOtlpConverter {

  private static final Logger log = LoggerFactory.getLogger(JfrToOtlpConverter.class);

  public enum Kind {
    PROTO,
    JSON,
    JSON_PRETTY
  }

  private static final class PathEntry {
    final Path path;
    final boolean ephemeral;

    PathEntry(Path path, boolean ephemeral) {
      this.path = path;
      this.ephemeral = ephemeral;
    }

    // ephemeral is part of identity so a caller file and a stream copy of the same path
    // stay distinct entries — otherwise reset() could delete a caller-owned file
    @Override
    public boolean equals(Object o) {
      if (o == null || getClass() != o.getClass()) return false;
      PathEntry pathEntry = (PathEntry) o;
      return ephemeral == pathEntry.ephemeral && Objects.equals(path, pathEntry.path);
    }

    @Override
    public int hashCode() {
      return Objects.hash(path, ephemeral);
    }
  }

  private static final String PROFILE_TYPE_CPU = "cpu";
  private static final String PROFILE_TYPE_WALL = "wall";
  private static final String PROFILE_TYPE_ALLOC = "alloc-samples";
  private static final String PROFILE_TYPE_LOCK = "lock-contention";

  private static final String UNIT_SAMPLES = "samples";
  private static final String UNIT_BYTES = "bytes";
  private static final String UNIT_NANOSECONDS = "nanoseconds";

  // Dictionary tables (shared across all samples)
  private final StringTable stringTable = new StringTable();
  private final FunctionTable functionTable = new FunctionTable();
  private final LocationTable locationTable = new LocationTable();
  private final StackTable stackTable = new StackTable();
  private final LinkTable linkTable = new LinkTable();
  private final AttributeTable attributeTable = new AttributeTable();

  // Stack trace cache: maps (stackTraceId, chunkOrdinal) → stack index; the key components are
  // compared exactly (the third component is unused), so distinct keys can never alias
  private final LongKeyIntMap stackTraceCache = new LongKeyIntMap(3, 1024);

  // Frame cache: maps (methodId, chunkOrdinal, lineNumber) → locationIndex, compared exactly
  private final LongKeyIntMap frameCache = new LongKeyIntMap(3, 1024);

  // Per-type attribute index arrays, lazily initialized once per conversion session and shared
  // across all samples of the same type to avoid per-sample allocation.
  private int[] cpuAttrIndices;
  private int[] wallAttrIndices;
  private int[] lockAttrIndices;
  // sample-type-only attribute array for alloc samples without a class name; a dedicated field
  // instead of a "" sentinel key in allocAttrCache so an empty-string class name can never
  // alias with the no-class-name case
  private int[] allocNoClassAttrIndices;

  // Alloc sample field availability: probed per chunk (field layout can differ between chunks),
  // so allocProbeChunkOrdinal tracks which chunk the cached result belongs to.
  private int allocProbeChunkOrdinal = -1;
  private boolean allocHasSizeWeight;
  private boolean allocHasAllocationSize;

  // Cached attribute indices per alloc class name, avoiding per-sample int[] allocation.
  private final java.util.Map<String, int[]> allocAttrCache = new java.util.HashMap<>();

  // Cached chunk ordinal to avoid re-assigning the chunk discriminator on every event.
  // A monotonic ordinal is used because identity hashes are not guaranteed unique — a collision
  // would silently attribute samples to the wrong chunk's cached stacks/frames.
  private Object lastChunk;
  private int chunkOrdinal;

  // RecordingData instances retained by addRecording(RecordingData) so their backing files
  // stay alive until convert() consumes them; released in reset()
  private final List<RecordingData> retainedRecordings = new ArrayList<>();

  // Sample collectors by profile type
  private final List<SampleData> cpuSamples = new ArrayList<>();
  private final List<SampleData> wallSamples = new ArrayList<>();
  private final List<SampleData> allocSamples = new ArrayList<>();
  private final List<SampleData> lockSamples = new ArrayList<>();

  // insertion-ordered so the concatenated original_payload and sample order are
  // deterministic for identical inputs
  private final Set<PathEntry> pathEntries = new LinkedHashSet<>();
  private final ProtobufEncoder protoEncoder = new ProtobufEncoder(64 * 1024);
  private ParsingContext parsingContext = new ParsingContextImpl();

  // Profile metadata
  private long startTimeNanos;
  private long endTimeNanos;
  private boolean timeRangeInitialized;

  // when set, the profile window is derived from the observed event timestamps instead of the
  // caller-supplied recording window (CLI conversions pass a wide synthetic window)
  private boolean deriveTimeBoundsFromEvents = false;
  private long minEventTimestampNanos = Long.MAX_VALUE;
  private long maxEventTimestampNanos = Long.MIN_VALUE;

  // Original payload support
  private boolean includeOriginalPayload = false;
  // per-conversion flag: the original payload is embedded only once per ProfilesData, in the
  // first non-empty profile — re-embedding the same recording in every sample kind would
  // multiply the payload size by the number of emitted profiles
  private boolean originalPayloadWritten = false;

  // Resource attributes written into the Resource message of ResourceProfiles
  private Map<String, String> resourceAttributes = Collections.emptyMap();

  private static final class SampleData {
    final int stackIndex;
    final int linkIndex;
    final long value;
    final long timestampNanos;
    final int[] attributeIndices;

    SampleData(
        int stackIndex, int linkIndex, long value, long timestampNanos, int[] attributeIndices) {
      this.stackIndex = stackIndex;
      this.linkIndex = linkIndex;
      this.value = value;
      this.timestampNanos = timestampNanos;
      this.attributeIndices = attributeIndices != null ? attributeIndices : new int[0];
    }
  }

  // attaches the raw JFR files as the original_payload blob; multiple files are
  // concatenated into a single blob carrying one file header per input — consumable only by
  // parsers accepting repeated headers (jafar does); standard single-header JFR readers may not
  public JfrToOtlpConverter setIncludeOriginalPayload(boolean include) {
    this.includeOriginalPayload = include;
    return this;
  }

  // empty by default - no resource message is emitted
  // setIncludeOriginalPayload, setDeriveTimeBoundsFromEvents and setResourceAttributes are
  // sticky — they survive reset() and apply to all subsequent conversions
  public JfrToOtlpConverter setResourceAttributes(Map<String, String> attributes) {
    this.resourceAttributes = attributes != null ? attributes : Collections.emptyMap();
    return this;
  }

  public JfrToOtlpConverter setDeriveTimeBoundsFromEvents(boolean derive) {
    this.deriveTimeBoundsFromEvents = derive;
    return this;
  }

  /**
   * Registers a recording for conversion. The converter retains it and releases it in {@link
   * #reset()}, so callers may release their own reference right away.
   *
   * @throws IllegalStateException if the recording has already been fully released
   */
  public JfrToOtlpConverter addRecording(RecordingData recordingData) throws IOException {
    // resolved before retaining, so a failing getPath() cannot leave the recording retained
    Path file = recordingData.getPath();
    // keep the recording (and its backing file) alive until convert() consumes it — the caller
    // may release its own reference in the meantime
    recordingData.retain();
    retainedRecordings.add(recordingData);
    if (file != null) {
      try {
        return addFile(file, recordingData.getStart(), recordingData.getEnd());
      } catch (RuntimeException | Error e) {
        rollbackRecording(recordingData);
        throw e;
      }
    }
    try (InputStream stream = recordingData.getStream()) {
      return addStream(stream, recordingData.getStart(), recordingData.getEnd());
    } catch (IOException | RuntimeException | Error e) {
      rollbackRecording(recordingData);
      throw e;
    }
  }

  // a failed registration must not leave the recording retained forever — drop the retained
  // reference so the caller's own release can retire the backing resource
  private void rollbackRecording(RecordingData recordingData) {
    retainedRecordings.remove(recordingData);
    recordingData.release();
  }

  public JfrToOtlpConverter addFile(Path jfrFile, Instant start, Instant end) {
    return addPathEntry(new PathEntry(jfrFile, false), start, end);
  }

  /**
   * Registers a JFR stream for conversion. The parser requires file access, so the stream is copied
   * to a temporary file which is deleted by {@link #reset()} (called at the end of {@link
   * #convert(Kind)}). A converter abandoned without {@code convert()} or {@code reset()} leaves the
   * copy behind.
   */
  public JfrToOtlpConverter addStream(InputStream jfrStream, Instant start, Instant end)
      throws IOException {
    // no deleteOnExit(): it keeps every registered path in a JVM-global list until exit, which
    // grows without bound in a long-running process converting a recording per upload
    Path tempFile = Files.createTempFile("jfr-convert-", ".jfr");
    try {
      Files.copy(jfrStream, tempFile, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException | RuntimeException e) {
      // the copy failed before the entry was registered — reclaim the temp file here
      try {
        Files.deleteIfExists(tempFile);
      } catch (IOException deleteFailure) {
        e.addSuppressed(deleteFailure);
      }
      throw e;
    }
    return addPathEntry(new PathEntry(tempFile, true), start, end);
  }

  private JfrToOtlpConverter addPathEntry(PathEntry pathEntry, Instant start, Instant end) {
    updateTimeRange(start, end);
    pathEntries.add(pathEntry);
    return this;
  }

  // merges all added recordings into a single ProfilesData with shared dictionary tables;
  // resets the converter afterwards so it is ready for reuse
  public byte[] convert(Kind kind) throws IOException {
    try {
      for (PathEntry pathEntry : pathEntries) {
        parseJfrEvents(pathEntry.path);
      }

      // override the caller-supplied window with the actual event range — the profile bounds
      // are metadata only (samples are never filtered by them)
      if (deriveTimeBoundsFromEvents && minEventTimestampNanos <= maxEventTimestampNanos) {
        startTimeNanos = minEventTimestampNanos;
        endTimeNanos = maxEventTimestampNanos;
      }

      switch (kind) {
        case JSON:
          return encodeProfilesDataAsJson(false);
        case JSON_PRETTY:
          return encodeProfilesDataAsJson(true);
        case PROTO:
        default:
          return encodeProfilesData();
      }
    } finally {
      reset();
    }
  }

  public byte[] convert() throws IOException {
    return convert(Kind.PROTO);
  }

  /**
   * Releases the retained recordings, deletes the temporary stream copies and clears all
   * per-conversion state. A failure to release one recording or delete one file is logged and does
   * not prevent the remaining cleanup.
   */
  public void reset() {
    try {
      releaseRetainedRecordings();
    } finally {
      try {
        deleteEphemeralFiles();
      } finally {
        resetConversionState();
      }
    }
  }

  // releases the recordings retained by addRecording(RecordingData)
  private void releaseRetainedRecordings() {
    try {
      for (RecordingData recording : retainedRecordings) {
        try {
          recording.release();
        } catch (RuntimeException e) {
          log.warn("Failed to release recording {}", recording, e);
        }
      }
    } finally {
      retainedRecordings.clear();
    }
  }

  // deletes the temporary copies made by addStream; caller-owned files added via addFile are
  // never touched
  private void deleteEphemeralFiles() {
    try {
      for (PathEntry entry : pathEntries) {
        if (!entry.ephemeral) {
          continue;
        }
        try {
          Files.deleteIfExists(entry.path);
        } catch (IOException | RuntimeException e) {
          log.debug("Failed to delete temporary JFR copy {}", entry.path, e);
        }
      }
    } finally {
      pathEntries.clear();
    }
  }

  private void resetConversionState() {
    stringTable.reset();
    functionTable.reset();
    locationTable.reset();
    stackTable.reset();
    linkTable.reset();
    attributeTable.reset();
    stackTraceCache.clear();
    frameCache.clear();
    cpuAttrIndices = null;
    wallAttrIndices = null;
    lockAttrIndices = null;
    allocNoClassAttrIndices = null;
    allocProbeChunkOrdinal = -1;
    allocAttrCache.clear();
    lastChunk = null;
    chunkOrdinal = 0;
    parsingContext = new ParsingContextImpl();
    minEventTimestampNanos = Long.MAX_VALUE;
    maxEventTimestampNanos = Long.MIN_VALUE;
    originalPayloadWritten = false;
    cpuSamples.clear();
    wallSamples.clear();
    allocSamples.clear();
    lockSamples.clear();
    startTimeNanos = 0;
    endTimeNanos = 0;
    timeRangeInitialized = false;
  }

  // chains the added JFR files into a single stream; JFR parsers process concatenated
  // recordings sequentially
  private InputStream createJfrPayloadStream() throws IOException {
    if (pathEntries.isEmpty()) {
      return null;
    }

    if (pathEntries.size() == 1) {
      return Files.newInputStream(pathEntries.iterator().next().path);
    }

    java.util.Enumeration<InputStream> streams =
        new java.util.Enumeration<InputStream>() {
          private final java.util.Iterator<PathEntry> iterator = pathEntries.iterator();

          @Override
          public boolean hasMoreElements() {
            return iterator.hasNext();
          }

          @Override
          public InputStream nextElement() {
            try {
              return Files.newInputStream(iterator.next().path);
            } catch (IOException e) {
              throw new RuntimeException(e);
            }
          }
        };

    return new java.io.SequenceInputStream(streams);
  }

  private void updateTimeRange(Instant start, Instant end) {
    long startNanos = start.getEpochSecond() * 1_000_000_000L + start.getNano();
    long endNanos = end.getEpochSecond() * 1_000_000_000L + end.getNano();

    // 0 is a legitimate timestamp (Instant.EPOCH), so track the unset state explicitly for both
    // bounds — an end at/before the epoch would otherwise leave the end bound at 0. The state is
    // read once, before either bound is updated, so the first range initializes both bounds.
    boolean first = !timeRangeInitialized;
    if (first || startNanos < startTimeNanos) {
      startTimeNanos = startNanos;
    }
    if (first || endNanos > endTimeNanos) {
      endTimeNanos = endNanos;
    }
    timeRangeInitialized = true;
  }

  private void parseJfrEvents(Path jfrFile) throws IOException {
    try (TypedJafarParser parser = TypedJafarParser.open(jfrFile, parsingContext)) {
      parser.handle(ExecutionSample.class, this::handleExecutionSample);
      parser.handle(JdkExecutionSample.class, this::handleJdkExecutionSample);
      parser.handle(JdkCPUTimeSample.class, this::handleJdkCPUTimeSample);
      parser.handle(JdkNativeMethodSample.class, this::handleJdkNativeMethodSample);
      parser.handle(MethodSample.class, this::handleMethodSample);
      parser.handle(ObjectSample.class, this::handleObjectSample);
      parser.handle(JavaMonitorEnter.class, this::handleMonitorEnter);
      parser.handle(JavaMonitorWait.class, this::handleMonitorWait);

      parser.run();
    } catch (Exception e) {
      throw new IOException(e);
    }
  }

  private void handleExecutionSample(ExecutionSample event, Control ctl) {
    if (event == null) {
      return;
    }
    int stackIndex = convertStackTrace(event::stackTrace, event.stackTraceId(), ctl);
    int linkIndex = extractLinkIndex(event.spanId(), event.localRootSpanId());
    long timestamp = convertTimestamp(event.startTime(), ctl);

    if (cpuAttrIndices == null) cpuAttrIndices = new int[] {getSampleTypeAttributeIndex("cpu")};
    cpuSamples.add(new SampleData(stackIndex, linkIndex, 1, timestamp, cpuAttrIndices));
  }

  // Standard OpenJDK sampling events carry no span correlation fields, so the link index stays 0
  private void handleJdkExecutionSample(JdkExecutionSample event, Control ctl) {
    if (event == null) {
      return;
    }
    int stackIndex = convertStackTrace(event::stackTrace, event.stackTraceId(), ctl);
    long timestamp = convertTimestamp(event.startTime(), ctl);

    if (cpuAttrIndices == null) cpuAttrIndices = new int[] {getSampleTypeAttributeIndex("cpu")};
    cpuSamples.add(new SampleData(stackIndex, 0, 1, timestamp, cpuAttrIndices));
  }

  private void handleJdkCPUTimeSample(JdkCPUTimeSample event, Control ctl) {
    if (event == null) {
      return;
    }
    int stackIndex = convertStackTrace(event::stackTrace, event.stackTraceId(), ctl);
    long timestamp = convertTimestamp(event.startTime(), ctl);

    if (cpuAttrIndices == null) cpuAttrIndices = new int[] {getSampleTypeAttributeIndex("cpu")};
    cpuSamples.add(new SampleData(stackIndex, 0, 1, timestamp, cpuAttrIndices));
  }

  // native-state samples count as CPU samples: they are the primary sample source in recordings
  // produced by the OpenJDK profiler without ddprof
  private void handleJdkNativeMethodSample(JdkNativeMethodSample event, Control ctl) {
    if (event == null) {
      return;
    }
    int stackIndex = convertStackTrace(event::stackTrace, event.stackTraceId(), ctl);
    long timestamp = convertTimestamp(event.startTime(), ctl);

    if (cpuAttrIndices == null) cpuAttrIndices = new int[] {getSampleTypeAttributeIndex("cpu")};
    cpuSamples.add(new SampleData(stackIndex, 0, 1, timestamp, cpuAttrIndices));
  }

  private void handleMethodSample(MethodSample event, Control ctl) {
    if (event == null) {
      return;
    }
    int stackIndex = convertStackTrace(event::stackTrace, event.stackTraceId(), ctl);
    int linkIndex = extractLinkIndex(event.spanId(), event.localRootSpanId());
    long timestamp = convertTimestamp(event.startTime(), ctl);

    if (wallAttrIndices == null) wallAttrIndices = new int[] {getSampleTypeAttributeIndex("wall")};
    wallSamples.add(new SampleData(stackIndex, linkIndex, 1, timestamp, wallAttrIndices));
  }

  private void handleObjectSample(ObjectSample event, Control ctl) {
    if (event == null) {
      return;
    }
    int stackIndex = convertStackTrace(event::stackTrace, event.stackTraceId(), ctl);
    int linkIndex = extractLinkIndex(event.spanId(), event.localRootSpanId());
    long timestamp = convertTimestamp(event.startTime(), ctl);
    int chunkOrdinal = getChunkOrdinal(ctl);

    // Probe size/weight and allocationSize field availability per chunk (field layout can differ
    // between chunks), reusing the result within the chunk to avoid per-sample exception overhead
    if (chunkOrdinal != allocProbeChunkOrdinal) {
      allocProbeChunkOrdinal = chunkOrdinal;
      allocHasSizeWeight = probeSizeWeight(event);
      allocHasAllocationSize = probeAllocationSize(event);
    }
    long size = 0;
    float weight = 0;
    if (allocHasSizeWeight) {
      size = event.size();
      weight = event.weight();
    }
    if (size == 0 && weight == 0) {
      // no usable size/weight: fall back to the raw allocation size, or record a zero-sized
      // sample when this chunk's events carry no size field at all
      size = allocHasAllocationSize ? event.allocationSize() : 0;
      weight = 1;
    }

    long upscaledSize = Math.round(size * weight);

    // Build attributes: sample.type + alloc.class (if available)
    int sampleTypeIndex = getSampleTypeAttributeIndex("alloc");
    String className = null;
    try {
      className = event.objectClass().name();
    } catch (Exception ignored) {
      // objectClass field doesn't exist in this JFR event - skip it
    }

    int[] attributeIndices;
    if (className != null && !className.isEmpty()) {
      // Cache the attribute indices array per class name to avoid per-sample allocation.
      attributeIndices = allocAttrCache.get(className);
      if (attributeIndices == null) {
        int keyIndex = stringTable.intern("alloc.class");
        int classAttrIndex = attributeTable.internString(keyIndex, className, 0);
        attributeIndices = new int[] {sampleTypeIndex, classAttrIndex};
        allocAttrCache.put(className, attributeIndices);
      }
    } else {
      // No class name: use the dedicated sample-type-only array, never a string-keyed cache
      // entry, so an empty-string class name cannot alias with this case
      if (allocNoClassAttrIndices == null) {
        allocNoClassAttrIndices = new int[] {sampleTypeIndex};
      }
      attributeIndices = allocNoClassAttrIndices;
    }

    allocSamples.add(
        new SampleData(stackIndex, linkIndex, upscaledSize, timestamp, attributeIndices));
  }

  private static boolean probeSizeWeight(ObjectSample event) {
    try {
      event.size();
      event.weight();
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  private static boolean probeAllocationSize(ObjectSample event) {
    try {
      event.allocationSize();
      return true;
    } catch (Exception e) {
      return false;
    }
  }

  private void handleMonitorEnter(JavaMonitorEnter event, Control ctl) {
    if (event == null) {
      return;
    }
    int stackIndex = convertStackTrace(event::stackTrace, event.stackTraceId(), ctl);
    long timestamp = convertTimestamp(event.startTime(), ctl);
    long durationNanos = ctl.chunkInfo().asDuration(event.duration()).toNanos();

    // linkIndex stays 0 (no link): the jdk.JavaMonitorEnter/Wait JFR event types carry no
    // spanId/localRootSpanId fields, so lock samples cannot be correlated with traces
    if (lockAttrIndices == null)
      lockAttrIndices = new int[] {getSampleTypeAttributeIndex("lock-contention")};
    lockSamples.add(new SampleData(stackIndex, 0, durationNanos, timestamp, lockAttrIndices));
  }

  private void handleMonitorWait(JavaMonitorWait event, Control ctl) {
    if (event == null) {
      return;
    }
    int stackIndex = convertStackTrace(event::stackTrace, event.stackTraceId(), ctl);
    long timestamp = convertTimestamp(event.startTime(), ctl);
    long durationNanos = ctl.chunkInfo().asDuration(event.duration()).toNanos();

    // linkIndex stays 0 (no link): the jdk.JavaMonitorEnter/Wait JFR event types carry no
    // spanId/localRootSpanId fields, so lock samples cannot be correlated with traces
    if (lockAttrIndices == null)
      lockAttrIndices = new int[] {getSampleTypeAttributeIndex("lock-contention")};
    lockSamples.add(new SampleData(stackIndex, 0, durationNanos, timestamp, lockAttrIndices));
  }

  private int getChunkOrdinal(Control ctl) {
    // jafar TypedJafarParser invokes the handle* callbacks on a single thread per parser run,
    // so this check-then-act update needs no synchronization
    Object chunk = ctl.chunkInfo();
    if (chunk != lastChunk) {
      lastChunk = chunk;
      chunkOrdinal++;
    }
    return chunkOrdinal;
  }

  @SuppressFBWarnings("DCN_NULLPOINTER_EXCEPTION")
  private JfrStackTrace safeGetStackTrace(java.util.function.Supplier<JfrStackTrace> supplier) {
    try {
      return supplier.get();
    } catch (NullPointerException e) {
      return null;
    }
  }

  private int convertStackTrace(
      java.util.function.Supplier<JfrStackTrace> stackTraceSupplier,
      long stackTraceId,
      Control ctl) {
    // key on the chunk ordinal too so per-chunk ids don't collide across chunks
    int chunkOrdinal = getChunkOrdinal(ctl);

    int cachedIndex = stackTraceCache.get3(stackTraceId, chunkOrdinal, 0);
    if (cachedIndex != -1) {
      return cachedIndex;
    }

    JfrStackTrace stackTrace = safeGetStackTrace(stackTraceSupplier);
    if (stackTrace == null) {
      stackTraceCache.put3(stackTraceId, chunkOrdinal, 0, 0);
      return 0;
    }

    JfrStackFrame[] frames = stackTrace.frames();
    if (frames == null || frames.length == 0) {
      stackTraceCache.put3(stackTraceId, chunkOrdinal, 0, 0);
      return 0;
    }

    int[] locationIndices = new int[frames.length];
    for (int i = 0; i < frames.length; i++) {
      locationIndices[i] = convertFrame(frames[i], ctl);
    }

    int stackIndex = stackTable.intern(locationIndices);
    stackTraceCache.put3(stackTraceId, chunkOrdinal, 0, stackIndex);
    return stackIndex;
  }

  private int convertFrame(JfrStackFrame frame, Control ctl) {
    if (frame == null) {
      return 0;
    }

    JfrMethod method = frame.method();
    if (method == null) {
      return 0;
    }

    int lineNumber = frame.lineNumber();
    long methodId = frame.methodId();

    // keyed on the chunk ordinal too so per-chunk CP indices don't collide across chunks; all
    // three components are compared exactly, so distinct frames can never share a cache entry
    int chunkOrdinal = getChunkOrdinal(ctl);
    int cached = frameCache.get3(methodId, chunkOrdinal, lineNumber);
    if (cached != -1) {
      return cached;
    }

    String methodName = method.name();
    JfrClass type = method.type();
    String className = type != null ? type.name() : null;

    long line = Math.max(lineNumber, 0);

    String fullName;
    if (className != null && !className.isEmpty()) {
      fullName = className + "." + (methodName != null ? methodName : "");
    } else {
      fullName = methodName != null ? methodName : "";
    }

    int nameIndex = stringTable.intern(fullName);
    // the fully qualified name doubles as the system name; JFR frames carry no source file
    // name, so filename stays unset (0)
    int functionIndex = functionTable.intern(nameIndex, nameIndex, 0, 0);
    int locationIndex = locationTable.intern(0, 0, functionIndex, line, 0);

    frameCache.put3(methodId, chunkOrdinal, lineNumber, locationIndex);
    return locationIndex;
  }

  private int extractLinkIndex(long spanId, long localRootSpanId) {
    // a link needs both ids: a span without its local root cannot be correlated with a trace
    if (spanId == 0 || localRootSpanId == 0) {
      return 0;
    }
    // the datadog.ExecutionSample JFR events only carry spanId/localRootSpanId, so the link's
    // trace_id is synthesized from localRootSpanId (high 8 bytes zero) — backends resolving
    // links by (trace_id, span_id) may fail to correlate these samples with the trace
    return linkTable.intern(localRootSpanId, spanId);
  }

  private int getSampleTypeAttributeIndex(String sampleType) {
    int keyIndex = stringTable.intern("sample.type");
    int unitIndex = 0; // No unit for string labels
    return attributeTable.internString(keyIndex, sampleType, unitIndex);
  }

  private long convertTimestamp(long startTimeTicks, Control ctl) {
    if (startTimeTicks == 0) {
      return 0;
    }
    Instant instant = ctl.chunkInfo().asInstant(startTimeTicks);
    long nanos = instant.getEpochSecond() * 1_000_000_000L + instant.getNano();
    if (deriveTimeBoundsFromEvents) {
      if (nanos < minEventTimestampNanos) {
        minEventTimestampNanos = nanos;
      }
      if (nanos > maxEventTimestampNanos) {
        maxEventTimestampNanos = nanos;
      }
    }
    return nanos;
  }

  private byte[] encodeProfilesData() throws IOException {
    ProtobufEncoder encoder = protoEncoder;
    encoder.reset();
    originalPayloadWritten = false;

    // ProfilesData message
    // Field 1: resource_profiles (repeated)
    encoder.writeNestedMessage(
        OtlpProtoFields.ProfilesData.RESOURCE_PROFILES,
        enc -> {
          try {
            encodeResourceProfiles(enc);
          } catch (IOException e) {
            throw new RuntimeException(e);
          }
        });

    // Field 2: dictionary
    encoder.writeNestedMessage(OtlpProtoFields.ProfilesData.DICTIONARY, this::encodeDictionary);

    return encoder.toByteArray();
  }

  private void encodeResourceProfiles(ProtobufEncoder encoder) throws IOException {
    // ResourceProfiles message
    // Field 1: resource (skipped when no attributes are set, e.g. for offline CLI conversion)
    if (!resourceAttributes.isEmpty()) {
      OtlpResourceAttributes.writeResource(encoder, resourceAttributes);
    }
    // Field 2: scope_profiles (repeated)
    encoder.writeNestedMessage(
        OtlpProtoFields.ResourceProfiles.SCOPE_PROFILES,
        enc -> {
          try {
            encodeScopeProfiles(enc);
          } catch (IOException e) {
            throw new RuntimeException(e);
          }
        });
  }

  private void encodeScopeProfiles(ProtobufEncoder encoder) throws IOException {
    // ScopeProfiles message
    // Field 2: profiles (repeated)
    // Encode each profile type that has samples

    if (!cpuSamples.isEmpty()) {
      encoder.writeNestedMessage(
          OtlpProtoFields.ScopeProfiles.PROFILES,
          enc -> {
            try {
              encodeProfile(enc, PROFILE_TYPE_CPU, UNIT_SAMPLES, cpuSamples, true);
            } catch (IOException e) {
              throw new RuntimeException(e);
            }
          });
    }

    if (!wallSamples.isEmpty()) {
      encoder.writeNestedMessage(
          OtlpProtoFields.ScopeProfiles.PROFILES,
          enc -> {
            try {
              encodeProfile(enc, PROFILE_TYPE_WALL, UNIT_SAMPLES, wallSamples, true);
            } catch (IOException e) {
              throw new RuntimeException(e);
            }
          });
    }

    if (!allocSamples.isEmpty()) {
      encoder.writeNestedMessage(
          OtlpProtoFields.ScopeProfiles.PROFILES,
          enc -> {
            try {
              // event-driven sample type — no period/period_type
              encodeProfile(enc, PROFILE_TYPE_ALLOC, UNIT_BYTES, allocSamples, false);
            } catch (IOException e) {
              throw new RuntimeException(e);
            }
          });
    }

    if (!lockSamples.isEmpty()) {
      encoder.writeNestedMessage(
          OtlpProtoFields.ScopeProfiles.PROFILES,
          enc -> {
            try {
              // event-driven sample type — no period/period_type
              encodeProfile(enc, PROFILE_TYPE_LOCK, UNIT_NANOSECONDS, lockSamples, false);
            } catch (IOException e) {
              throw new RuntimeException(e);
            }
          });
    }
  }

  private void encodeProfile(
      ProtobufEncoder encoder,
      String profileType,
      String unit,
      List<SampleData> samples,
      boolean periodic)
      throws IOException {
    // Profile message

    // Field 1: sample_type
    int typeIndex = stringTable.intern(profileType);
    int unitIndex = stringTable.intern(unit);
    encoder.writeNestedMessage(
        OtlpProtoFields.Profile.SAMPLE_TYPE, enc -> encodeValueType(enc, typeIndex, unitIndex));

    // Field 2: samples (repeated)
    for (SampleData sample : samples) {
      encoder.writeNestedMessage(OtlpProtoFields.Profile.SAMPLES, enc -> encodeSample(enc, sample));
    }

    // Field 3: time_unix_nano
    encoder.writeFixed64Field(OtlpProtoFields.Profile.TIME_UNIX_NANO, startTimeNanos);

    // Field 4: duration_nano — clamped so a reversed window cannot underflow
    encoder.writeVarintField(
        OtlpProtoFields.Profile.DURATION_NANO, Math.max(0, endTimeNanos - startTimeNanos));

    // Field 5: period_type (same as sample_type); omitted for event-driven profiles where a
    // period=1 would assert a false 1-byte/1-nanosecond sampling period
    if (periodic) {
      encoder.writeNestedMessage(
          OtlpProtoFields.Profile.PERIOD_TYPE, enc -> encodeValueType(enc, typeIndex, unitIndex));

      // Field 6: period (1 for count-based)
      encoder.writeVarintField(OtlpProtoFields.Profile.PERIOD, 1);
    }

    // Field 7: profile_id (16 bytes UUID)
    byte[] profileId = generateProfileId();
    encoder.writeBytesField(OtlpProtoFields.Profile.PROFILE_ID, profileId);

    // Fields 9 & 10: original_payload_format and original_payload (if enabled)
    encodeOriginalPayload(encoder);
  }

  /**
   * Writes the original_payload_format and original_payload fields of a Profile message, if
   * enabled. Package-private for tests: the zero-byte payload case cannot be reached through {@link
   * #convert(Kind)}, since any parsed sample implies a non-empty recording.
   */
  void encodeOriginalPayload(ProtobufEncoder encoder) throws IOException {
    // embedded only once per ProfilesData — the recording is shared by every emitted profile,
    // and repeating it per sample kind would multiply the payload by the profile count
    if (includeOriginalPayload && !pathEntries.isEmpty() && !originalPayloadWritten) {
      long totalSize = 0;
      for (PathEntry entry : pathEntries) {
        totalSize += Files.size(entry.path);
      }

      // the format is only meaningful next to payload bytes — skip both when there are none
      if (totalSize > 0) {
        encoder.writeStringField(OtlpProtoFields.Profile.ORIGINAL_PAYLOAD_FORMAT, "jfr");
        encoder.writeBytesField(
            OtlpProtoFields.Profile.ORIGINAL_PAYLOAD, createJfrPayloadStream(), totalSize);
        originalPayloadWritten = true;
      }
    }
  }

  private void encodeValueType(ProtobufEncoder encoder, int typeIndex, int unitIndex) {
    encoder.writeVarintField(OtlpProtoFields.ValueType.TYPE_STRINDEX, typeIndex);
    encoder.writeVarintField(OtlpProtoFields.ValueType.UNIT_STRINDEX, unitIndex);
  }

  private void encodeSample(ProtobufEncoder encoder, SampleData sample) {
    // Field 1: stack_index
    encoder.writeVarintField(OtlpProtoFields.Sample.STACK_INDEX, sample.stackIndex);

    // Field 2: attribute_indices (packed repeated int32 - proto3 default)
    if (sample.attributeIndices.length > 0) {
      encoder.writePackedVarintField(
          OtlpProtoFields.Sample.ATTRIBUTE_INDICES, sample.attributeIndices);
    }

    // Field 3: link_index
    encoder.writeVarintField(OtlpProtoFields.Sample.LINK_INDEX, sample.linkIndex);

    // Field 4: values (packed)
    encoder.writePackedVarintField(OtlpProtoFields.Sample.VALUES, sample.value);

    // Field 5: timestamps_unix_nano (packed)
    if (sample.timestampNanos > 0) {
      encoder.writePackedFixed64Field(
          OtlpProtoFields.Sample.TIMESTAMPS_UNIX_NANO, sample.timestampNanos);
    }
  }

  private void encodeDictionary(ProtobufEncoder encoder) {
    // ProfilesDictionary message
    // every table must carry at least its index-0 (null/unset sentinel) entry per the OTLP spec

    // Field 1: mapping_table — locations never reference a mapping, so only the zero-value
    // entry at index 0 is written
    encoder.writeTag(
        OtlpProtoFields.ProfilesDictionary.MAPPING_TABLE,
        ProtobufEncoder.WIRETYPE_LENGTH_DELIMITED);
    encoder.writeVarint(0);

    // Field 2: location_table
    for (int i = 0; i < locationTable.size(); i++) {
      final int idx = i;
      encoder.writeNestedMessage(
          OtlpProtoFields.ProfilesDictionary.LOCATION_TABLE, enc -> encodeLocation(enc, idx));
    }

    // Field 3: function_table
    for (int i = 0; i < functionTable.size(); i++) {
      final int idx = i;
      encoder.writeNestedMessage(
          OtlpProtoFields.ProfilesDictionary.FUNCTION_TABLE, enc -> encodeFunction(enc, idx));
    }

    // Field 4: link_table
    for (int i = 0; i < linkTable.size(); i++) {
      final int idx = i;
      encoder.writeNestedMessage(
          OtlpProtoFields.ProfilesDictionary.LINK_TABLE, enc -> encodeLink(enc, idx));
    }

    // Field 5: string_table (repeated strings)
    // every entry must be written, including the empty index-0 sentinel — writeStringField
    // skips empty strings, which would shift all subsequent indices
    for (String s : stringTable.getStrings()) {
      encoder.writeTag(
          OtlpProtoFields.ProfilesDictionary.STRING_TABLE,
          ProtobufEncoder.WIRETYPE_LENGTH_DELIMITED);
      encoder.writeString(s);
    }

    // Field 6: attribute_table
    for (int i = 0; i < attributeTable.size(); i++) {
      final int idx = i;
      encoder.writeNestedMessage(
          OtlpProtoFields.ProfilesDictionary.ATTRIBUTE_TABLE, enc -> encodeAttribute(enc, idx));
    }

    // Field 7: stack_table
    for (int i = 0; i < stackTable.size(); i++) {
      final int idx = i;
      encoder.writeNestedMessage(
          OtlpProtoFields.ProfilesDictionary.STACK_TABLE, enc -> encodeStack(enc, idx));
    }
  }

  private void encodeLocation(ProtobufEncoder encoder, int index) {
    LocationTable.LocationEntry entry = locationTable.get(index);

    // Field 1: mapping_index (zero values are skipped by writeVarintField; the index 0
    // sentinel is an empty message, which is valid per proto3)
    encoder.writeVarintField(OtlpProtoFields.Location.MAPPING_INDEX, entry.mappingIndex);

    // Field 2: address
    encoder.writeVarintField(OtlpProtoFields.Location.ADDRESS, entry.address);

    // Field 3: lines (repeated)
    for (LocationTable.LineEntry line : entry.lines) {
      encoder.writeNestedMessage(OtlpProtoFields.Location.LINES, enc -> encodeLine(enc, line));
    }
  }

  private void encodeLine(ProtobufEncoder encoder, LocationTable.LineEntry line) {
    encoder.writeVarintField(OtlpProtoFields.Line.FUNCTION_INDEX, line.functionIndex);
    encoder.writeVarintField(OtlpProtoFields.Line.LINE, line.line);
    encoder.writeVarintField(OtlpProtoFields.Line.COLUMN, line.column);
  }

  private void encodeFunction(ProtobufEncoder encoder, int index) {
    FunctionTable.FunctionEntry entry = functionTable.get(index);

    encoder.writeVarintField(OtlpProtoFields.Function.NAME_STRINDEX, entry.nameIndex);
    encoder.writeVarintField(OtlpProtoFields.Function.SYSTEM_NAME_STRINDEX, entry.systemNameIndex);
    encoder.writeVarintField(OtlpProtoFields.Function.FILENAME_STRINDEX, entry.filenameIndex);
    encoder.writeVarintField(OtlpProtoFields.Function.START_LINE, entry.startLine);
  }

  private void encodeLink(ProtobufEncoder encoder, int index) {
    if (index == 0) {
      return; // the index-0 sentinel must be the zero value (empty trace and span ids)
    }
    LinkTable.LinkEntry entry = linkTable.get(index);

    encoder.writeBytesField(OtlpProtoFields.Link.TRACE_ID, entry.traceId);
    encoder.writeBytesField(OtlpProtoFields.Link.SPAN_ID, entry.spanId);
  }

  private void encodeStack(ProtobufEncoder encoder, int index) {
    StackTable.StackEntry entry = stackTable.get(index);

    // For index 0 (null sentinel), location_indices is empty
    // writePackedVarintField handles empty arrays by writing nothing, but writeNestedMessage
    // now always writes the message envelope (tag + length=0) even if the content is empty
    encoder.writePackedVarintField(OtlpProtoFields.Stack.LOCATION_INDICES, entry.locationIndices);
  }

  private void encodeAttribute(ProtobufEncoder encoder, int index) {
    if (index == 0) {
      return; // the index-0 sentinel must be the zero value (no key, no value)
    }
    AttributeTable.AttributeEntry entry = attributeTable.get(index);

    // Field 1: key_strindex
    encoder.writeVarintField(OtlpProtoFields.KeyValueAndUnit.KEY_STRINDEX, entry.keyIndex);

    // Field 2: value (AnyValue oneof)
    encoder.writeNestedMessage(
        OtlpProtoFields.KeyValueAndUnit.VALUE,
        enc -> {
          switch (entry.valueType) {
            case STRING:
              // write the oneof field even for an empty string — writeStringField would skip
              // it entirely, leaving the AnyValue with no field set (proto3 reads that as
              // an unset value rather than string_value="")
              String stringValue = (String) entry.value;
              if (stringValue == null || stringValue.isEmpty()) {
                enc.writeTag(
                    OtlpProtoFields.AnyValue.STRING_VALUE,
                    ProtobufEncoder.WIRETYPE_LENGTH_DELIMITED);
                enc.writeVarint(0);
              } else {
                enc.writeStringField(OtlpProtoFields.AnyValue.STRING_VALUE, stringValue);
              }
              break;
            case BOOL:
              enc.writeBoolField(OtlpProtoFields.AnyValue.BOOL_VALUE, (Boolean) entry.value);
              break;
            case INT:
              // int_value is a plain int64 — standard varint, not zigzag
              enc.writeVarintField(OtlpProtoFields.AnyValue.INT_VALUE, (Long) entry.value);
              break;
            case DOUBLE:
              // Note: protobuf doubles are fixed64, not varint
              long doubleBits = Double.doubleToRawLongBits((Double) entry.value);
              enc.writeFixed64Field(OtlpProtoFields.AnyValue.DOUBLE_VALUE, doubleBits);
              break;
          }
        });

    // Field 3: unit_strindex
    encoder.writeVarintField(OtlpProtoFields.KeyValueAndUnit.UNIT_STRINDEX, entry.unitIndex);
  }

  private byte[] generateProfileId() {
    // Use ThreadLocalRandom instead of UUID.randomUUID (which uses SecureRandom and can block
    // on entropy). Profile IDs are not security-sensitive.
    long msb = ThreadLocalRandom.current().nextLong();
    long lsb = ThreadLocalRandom.current().nextLong();
    byte[] bytes = new byte[16];
    for (int i = 0; i < 8; i++) {
      bytes[i] = (byte) ((msb >> (56 - i * 8)) & 0xFF);
      bytes[i + 8] = (byte) ((lsb >> (56 - i * 8)) & 0xFF);
    }
    return bytes;
  }

  // JSON encoding methods

  // JSON output is a debug format: unlike PROTO it does not carry
  // original_payload / original_payload_format, even when includeOriginalPayload is set
  private byte[] encodeProfilesDataAsJson(boolean prettyPrint) {
    JsonWriter json = new JsonWriter();
    json.beginObject();

    // resource_profiles array
    json.name("resource_profiles").beginArray();
    encodeResourceProfilesJson(json);
    json.endArray();

    // dictionary
    json.name("dictionary");
    encodeDictionaryJson(json);

    json.endObject();
    byte[] compactJson = json.toByteArray();

    return prettyPrint ? prettyPrintJson(compactJson) : compactJson;
  }

  private byte[] prettyPrintJson(byte[] compactJson) {
    String compact = new String(compactJson, java.nio.charset.StandardCharsets.UTF_8);
    StringBuilder pretty = new StringBuilder(compact.length() + compact.length() / 4);
    int indent = 0;
    boolean inString = false;
    boolean escape = false;

    for (int i = 0; i < compact.length(); i++) {
      char c = compact.charAt(i);

      if (escape) {
        pretty.append(c);
        escape = false;
        continue;
      }

      if (c == '\\') {
        pretty.append(c);
        escape = true;
        continue;
      }

      if (c == '"') {
        pretty.append(c);
        inString = !inString;
        continue;
      }

      if (inString) {
        pretty.append(c);
        continue;
      }

      switch (c) {
        case '{':
        case '[':
          pretty.append(c).append('\n');
          indent++;
          appendIndent(pretty, indent);
          break;
        case '}':
        case ']':
          pretty.append('\n');
          indent--;
          appendIndent(pretty, indent);
          pretty.append(c);
          break;
        case ',':
          pretty.append(c).append('\n');
          appendIndent(pretty, indent);
          break;
        case ':':
          pretty.append(c).append(' ');
          break;
        default:
          if (!Character.isWhitespace(c)) {
            pretty.append(c);
          }
          break;
      }
    }

    return pretty.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
  }

  private void appendIndent(StringBuilder sb, int indent) {
    for (int i = 0; i < indent * 2; i++) {
      sb.append(' ');
    }
  }

  private void encodeResourceProfilesJson(JsonWriter json) {
    json.beginObject();

    // resource with standard KeyValue attributes
    if (!resourceAttributes.isEmpty()) {
      json.name("resource").beginObject();
      json.name("attributes").beginArray();
      for (Map.Entry<String, String> entry : resourceAttributes.entrySet()) {
        String value = entry.getValue();
        if (value == null || value.isEmpty()) {
          continue;
        }
        json.beginObject();
        json.name("key").value(entry.getKey());
        json.name("value").beginObject();
        json.name("stringValue").value(value);
        json.endObject();
        json.endObject();
      }
      json.endArray();
      json.endObject();
    }

    // scope_profiles array
    json.name("scope_profiles").beginArray();
    encodeScopeProfilesJson(json);
    json.endArray();

    json.endObject();
  }

  private void encodeScopeProfilesJson(JsonWriter json) {
    json.beginObject();

    // profiles array
    json.name("profiles").beginArray();

    if (!cpuSamples.isEmpty()) {
      encodeProfileJson(json, PROFILE_TYPE_CPU, UNIT_SAMPLES, cpuSamples, true);
    }

    if (!wallSamples.isEmpty()) {
      encodeProfileJson(json, PROFILE_TYPE_WALL, UNIT_SAMPLES, wallSamples, true);
    }

    if (!allocSamples.isEmpty()) {
      encodeProfileJson(json, PROFILE_TYPE_ALLOC, UNIT_BYTES, allocSamples, false);
    }

    if (!lockSamples.isEmpty()) {
      encodeProfileJson(json, PROFILE_TYPE_LOCK, UNIT_NANOSECONDS, lockSamples, false);
    }

    json.endArray();
    json.endObject();
  }

  private void encodeProfileJson(
      JsonWriter json,
      String profileType,
      String unit,
      List<SampleData> samples,
      boolean periodic) {
    json.beginObject();

    // sample_type
    int typeIndex = stringTable.intern(profileType);
    int unitIndex = stringTable.intern(unit);
    json.name("sample_type");
    encodeValueTypeJson(json, typeIndex, unitIndex);

    // samples array
    json.name("samples").beginArray();
    for (SampleData sample : samples) {
      encodeSampleJson(json, sample);
    }
    json.endArray();

    // time_unix_nano
    json.name("time_unix_nano").value(startTimeNanos);

    // duration_nano — clamped to match the PROTO path
    json.name("duration_nano").value(Math.max(0, endTimeNanos - startTimeNanos));

    // period_type / period: only for periodic profiles, mirroring the PROTO encoding
    if (periodic) {
      json.name("period_type");
      encodeValueTypeJson(json, typeIndex, unitIndex);

      json.name("period").value(1);
    }

    // profile_id (as hex string for readability)
    byte[] profileId = generateProfileId();
    StringBuilder hexId = new StringBuilder(32);
    for (byte b : profileId) {
      hexId.append(String.format("%02x", b));
    }
    json.name("profile_id").value(hexId.toString());

    json.endObject();
  }

  private void encodeValueTypeJson(JsonWriter json, int typeIndex, int unitIndex) {
    json.beginObject();
    json.name("type_strindex").value(typeIndex);
    json.name("unit_strindex").value(unitIndex);
    json.endObject();
  }

  private void encodeSampleJson(JsonWriter json, SampleData sample) {
    json.beginObject();

    // stack_index
    json.name("stack_index").value(sample.stackIndex);

    // link_index
    if (sample.linkIndex > 0) {
      json.name("link_index").value(sample.linkIndex);
    }

    // values array
    json.name("values").beginArray().value(sample.value).endArray();

    // attribute_indices array (mirrors the packed proto field; carries sample.type and alloc.class)
    if (sample.attributeIndices.length > 0) {
      json.name("attribute_indices").beginArray();
      for (int attributeIndex : sample.attributeIndices) {
        json.value(attributeIndex);
      }
      json.endArray();
    }

    // timestamps_unix_nano array
    if (sample.timestampNanos > 0) {
      json.name("timestamps_unix_nano").beginArray().value(sample.timestampNanos).endArray();
    }

    json.endObject();
  }

  private void encodeDictionaryJson(JsonWriter json) {
    json.beginObject();

    // every table must carry at least its index-0 (null/unset sentinel) entry per the OTLP spec

    // mapping_table array (zero-value entry only, see encodeDictionary)
    json.name("mapping_table").beginArray();
    json.beginObject();
    json.endObject();
    json.endArray();

    // location_table array
    json.name("location_table").beginArray();
    for (int i = 0; i < locationTable.size(); i++) {
      encodeLocationJson(json, i);
    }
    json.endArray();

    // function_table array
    json.name("function_table").beginArray();
    for (int i = 0; i < functionTable.size(); i++) {
      encodeFunctionJson(json, i);
    }
    json.endArray();

    // link_table array
    json.name("link_table").beginArray();
    for (int i = 0; i < linkTable.size(); i++) {
      encodeLinkJson(json, i);
    }
    json.endArray();

    // string_table array
    json.name("string_table").beginArray();
    for (String s : stringTable.getStrings()) {
      json.value(s);
    }
    json.endArray();

    // attribute_table array
    json.name("attribute_table").beginArray();
    for (int i = 0; i < attributeTable.size(); i++) {
      encodeAttributeJson(json, i);
    }
    json.endArray();

    // stack_table array
    json.name("stack_table").beginArray();
    for (int i = 0; i < stackTable.size(); i++) {
      encodeStackJson(json, i);
    }
    json.endArray();

    json.endObject();
  }

  private void encodeLocationJson(JsonWriter json, int index) {
    LocationTable.LocationEntry entry = locationTable.get(index);
    json.beginObject();

    // mapping_index
    json.name("mapping_index").value(entry.mappingIndex);

    // address
    json.name("address").value(entry.address);

    // lines array
    json.name("lines").beginArray();
    for (LocationTable.LineEntry line : entry.lines) {
      encodeLineJson(json, line);
    }
    json.endArray();

    json.endObject();
  }

  private void encodeLineJson(JsonWriter json, LocationTable.LineEntry line) {
    json.beginObject();
    json.name("function_index").value(line.functionIndex);
    json.name("line").value(line.line);
    if (line.column > 0) {
      json.name("column").value(line.column);
    }
    json.endObject();
  }

  private void encodeFunctionJson(JsonWriter json, int index) {
    FunctionTable.FunctionEntry entry = functionTable.get(index);
    json.beginObject();

    json.name("name_strindex").value(entry.nameIndex);
    json.name("system_name_strindex").value(entry.systemNameIndex);
    json.name("filename_strindex").value(entry.filenameIndex);
    if (entry.startLine > 0) {
      json.name("start_line").value(entry.startLine);
    }

    json.endObject();
  }

  private void encodeLinkJson(JsonWriter json, int index) {
    json.beginObject();
    if (index == 0) {
      json.endObject();
      return;
    }
    LinkTable.LinkEntry entry = linkTable.get(index);

    // Encode trace_id and span_id as hex strings for readability
    StringBuilder traceIdHex = new StringBuilder(32);
    for (byte b : entry.traceId) {
      traceIdHex.append(String.format("%02x", b));
    }
    json.name("trace_id").value(traceIdHex.toString());

    StringBuilder spanIdHex = new StringBuilder(16);
    for (byte b : entry.spanId) {
      spanIdHex.append(String.format("%02x", b));
    }
    json.name("span_id").value(spanIdHex.toString());

    json.endObject();
  }

  private void encodeAttributeJson(JsonWriter json, int index) {
    json.beginObject();
    if (index == 0) {
      json.endObject();
      return;
    }
    AttributeTable.AttributeEntry entry = attributeTable.get(index);

    // key_strindex
    json.name("key_strindex").value(entry.keyIndex);

    // value object (AnyValue)
    json.name("value").beginObject();
    switch (entry.valueType) {
      case STRING:
        json.name("string_value").value((String) entry.value);
        break;
      case BOOL:
        json.name("bool_value").value((Boolean) entry.value);
        break;
      case INT:
        json.name("int_value").value((Long) entry.value);
        break;
      case DOUBLE:
        json.name("double_value").value((Double) entry.value);
        break;
    }
    json.endObject();

    // unit_strindex
    json.name("unit_strindex").value(entry.unitIndex);

    json.endObject();
  }

  private void encodeStackJson(JsonWriter json, int index) {
    StackTable.StackEntry entry = stackTable.get(index);
    json.beginObject();

    // location_indices array
    json.name("location_indices").beginArray();
    for (int locationIndex : entry.locationIndices) {
      json.value(locationIndex);
    }
    json.endArray();

    json.endObject();
  }
}
