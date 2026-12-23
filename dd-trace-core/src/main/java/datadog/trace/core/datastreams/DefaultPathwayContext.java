package datadog.trace.core.datastreams;

import static java.nio.charset.StandardCharsets.ISO_8859_1;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.MILLISECONDS;

import com.datadoghq.sketch.ddsketch.encoding.ByteArrayInput;
import com.datadoghq.sketch.ddsketch.encoding.GrowingByteArrayOutput;
import com.datadoghq.sketch.ddsketch.encoding.VarEncodingHelper;
import datadog.context.propagation.CarrierVisitor;
import datadog.trace.api.datastreams.DataStreamsContext;
import datadog.trace.api.datastreams.DataStreamsTags;
import datadog.trace.api.datastreams.PathwayContext;
import datadog.trace.api.datastreams.StatsPoint;
import datadog.trace.api.time.TimeSource;
import datadog.trace.util.Base64Decoding;
import datadog.trace.util.FNV64Hash;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.util.Base64;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class DefaultPathwayContext implements PathwayContext {
  private static final Logger log = LoggerFactory.getLogger(DefaultPathwayContext.class);

  /**
   * Longest encoded context accepted by {@link #decode}. A context is an 8-byte hash and two
   * varints, Base64-encoded with padding: at most 36 characters with this encoder's 9-byte varints,
   * or 40 with 10-byte varints.
   */
  static final int MAX_ENCODED_LENGTH = 64;

  /** Shortest decoded context: an 8-byte hash and two 1-byte varints. */
  private static final int MIN_DECODED_LENGTH = 10;

  private static final byte TRANSACTION_MARKER = (byte) 0xD7;

  private final TimeSource timeSource;
  private final String serviceNameOverride;
  private final GrowingByteArrayOutput outputBuffer =
      GrowingByteArrayOutput.withInitialCapacity(20);

  // pathwayStartNanos is nanoseconds since epoch
  // Nano ticks is necessary because time differences should use a monotonically increasing clock
  // ticks is not comparable across JVMs
  private long pathwayStartNanos;
  private long pathwayStartNanoTicks;
  private long edgeStartNanoTicks;
  private StatsPoint savedStats;
  private StatsPoint heldPoint;
  private long heldPointSpanId;
  private StatsPoint httpServerPoint;
  private long transactionId;
  private long hash;
  private boolean started;
  // state variables used to memoize the pathway hash with
  // direction != current direction
  private long closestOppositeDirectionHash;
  private DataStreamsTags.Direction previousDirection;

  public DefaultPathwayContext(TimeSource timeSource, String serviceNameOverride) {
    this.timeSource = timeSource;
    this.serviceNameOverride = serviceNameOverride;
  }

  private DefaultPathwayContext(
      TimeSource timeSource,
      long pathwayStartNanos,
      long pathwayStartNanoTicks,
      long edgeStartNanoTicks,
      long hash,
      long transactionId,
      String serviceNameOverride) {
    this(timeSource, serviceNameOverride);
    this.transactionId = transactionId;
    this.pathwayStartNanos = pathwayStartNanos;
    this.pathwayStartNanoTicks = pathwayStartNanoTicks;
    this.edgeStartNanoTicks = edgeStartNanoTicks;
    this.hash = hash;
    this.closestOppositeDirectionHash = hash;
    this.started = true;
  }

  @Override
  public boolean isStarted() {
    return started;
  }

  @Override
  public long getHash() {
    return hash;
  }

  @Override
  public void setCheckpoint(DataStreamsContext context, Consumer<StatsPoint> pointConsumer) {
    // resolve the tags under the service this checkpoint is reported under, and hash them before
    // taking the lock: child spans share a started pathway, so they'd wait on each other's hashing
    DataStreamsTags tags = context.tagsForService(serviceNameOverride);
    tags.getHash();
    setCheckpoint(context, tags, pointConsumer);
  }

  private synchronized void setCheckpoint(
      DataStreamsContext context, DataStreamsTags tags, Consumer<StatsPoint> pointConsumer) {
    long startNanos = timeSource.getCurrentTimeNanos();
    long nanoTicks = timeSource.getNanoTicks();

    if (!started) {
      long defaultTimestamp = context.defaultTimestamp();
      if (defaultTimestamp == 0) {
        pathwayStartNanos = startNanos;
        pathwayStartNanoTicks = nanoTicks;
        edgeStartNanoTicks = nanoTicks;
      } else {
        pathwayStartNanos = MILLISECONDS.toNanos(defaultTimestamp);
        pathwayStartNanoTicks =
            nanoTicks - MILLISECONDS.toNanos(timeSource.getCurrentTimeMillis() - defaultTimestamp);
        edgeStartNanoTicks = pathwayStartNanoTicks;
      }

      hash = 0;
      started = true;
      log.debug("Started {}", this);
    }

    // generate node hash
    long nodeHash = tags.getHash();
    // loop protection - a node should not be chosen as parent
    // for a sequential node with the same direction, as this
    // will cause a `cardinality explosion` for hash / parentHash tag values
    DataStreamsTags.Direction direction = tags.getDirectionValue();
    if (direction == previousDirection && previousDirection != null) {
      hash = closestOppositeDirectionHash;
    } else {
      previousDirection = direction;
      closestOppositeDirectionHash = hash;
    }

    long newHash = generatePathwayHash(nodeHash, hash);
    long aggregationHash = aggregationHash(tags, newHash);

    long pathwayLatencyNano = Math.max(0, nanoTicks - pathwayStartNanoTicks);
    long edgeLatencyNano = Math.max(0, nanoTicks - edgeStartNanoTicks);

    StatsPoint point =
        new StatsPoint(
            tags,
            newHash,
            hash,
            aggregationHash,
            startNanos,
            pathwayLatencyNano,
            edgeLatencyNano,
            context.payloadSizeBytes(),
            serviceNameOverride,
            transactionId,
            null);
    edgeStartNanoTicks = nanoTicks;
    hash = newHash;
    if (context == DataStreamsContext.forHttpServer()) {
      httpServerPoint = point;
    }

    pointConsumer.accept(point);
  }

  @Override
  public StatsPoint leafCheckpoint(DataStreamsContext context) {
    DataStreamsTags tags = context.tagsForService(serviceNameOverride);
    tags.getHash();
    return leafCheckpoint(context, tags);
  }

  private synchronized StatsPoint leafCheckpoint(DataStreamsContext context, DataStreamsTags tags) {
    long nanoTicks = timeSource.getNanoTicks();
    long parentHash = 0;
    long pathwayLatencyNano = 0;
    long edgeLatencyNano = 0;
    if (started) {
      parentHash =
          tags.getDirectionValue() == previousDirection ? closestOppositeDirectionHash : hash;
      pathwayLatencyNano = Math.max(0, nanoTicks - pathwayStartNanoTicks);
      edgeLatencyNano = Math.max(0, nanoTicks - edgeStartNanoTicks);
    }
    long leafHash = generatePathwayHash(tags.getHash(), parentHash);
    return new StatsPoint(
        tags,
        leafHash,
        parentHash,
        aggregationHash(tags, leafHash),
        timeSource.getCurrentTimeNanos(),
        pathwayLatencyNano,
        edgeLatencyNano,
        context.payloadSizeBytes(),
        serviceNameOverride,
        transactionId,
        null);
  }

  @Override
  public void saveStats(StatsPoint point) {
    this.savedStats = point;
  }

  @Override
  public StatsPoint getSavedStats() {
    return this.savedStats;
  }

  @Override
  @SuppressFBWarnings(
      value = "USO_UNSAFE_METHOD_SYNCHRONIZATION",
      justification =
          "Agent-internal pathway object; instances do not escape to application code that could synchronize on the monitor.")
  public synchronized long getTransactionId() {
    return transactionId;
  }

  @Override
  @SuppressFBWarnings(
      value = "USO_UNSAFE_METHOD_SYNCHRONIZATION",
      justification =
          "Agent-internal pathway object; instances do not escape to application code that could synchronize on the monitor.")
  public synchronized StatsPoint holdPoint(StatsPoint point, long spanId) {
    StatsPoint previous = heldPoint;
    heldPoint = point;
    heldPointSpanId = spanId;
    return previous;
  }

  @Override
  @SuppressFBWarnings(
      value = "USO_UNSAFE_METHOD_SYNCHRONIZATION",
      justification =
          "Agent-internal pathway object; instances do not escape to application code that could synchronize on the monitor.")
  public synchronized StatsPoint takeHeldPoint(long spanId) {
    if (heldPoint == null || heldPointSpanId != spanId) {
      return null;
    }
    StatsPoint point = heldPoint;
    heldPoint = null;
    return point;
  }

  @Override
  @SuppressFBWarnings(
      value = "USO_UNSAFE_METHOD_SYNCHRONIZATION",
      justification =
          "Agent-internal pathway object; instances do not escape to application code that could synchronize on the monitor.")
  public synchronized StatsPoint getHttpServerPoint() {
    return httpServerPoint;
  }

  @Override
  @SuppressFBWarnings(
      value = "USO_UNSAFE_METHOD_SYNCHRONIZATION",
      justification =
          "Agent-internal pathway object; instances do not escape to application code that could synchronize on the monitor.")
  public synchronized StatsPoint startBusinessTransaction(
      StatsPoint request, String name, String path, long id) {
    if (transactionId != 0 || hash != request.getHash()) {
      return request;
    }
    DataStreamsTags tags = request.getTags().withBusinessTransaction(name);
    transactionId = id;
    previousDirection = tags.getDirectionValue();
    closestOppositeDirectionHash = 0;
    pathwayStartNanos = request.getTimestampNanos();
    pathwayStartNanoTicks = edgeStartNanoTicks;
    hash = generatePathwayHash(tags.getHash(), 0);
    httpServerPoint =
        new StatsPoint(
            tags,
            hash,
            0,
            aggregationHash(tags, hash),
            request.getTimestampNanos(),
            0,
            0,
            request.getPayloadSizeBytes(),
            serviceNameOverride,
            id,
            path);
    return httpServerPoint;
  }

  @Override
  @SuppressFBWarnings(
      value = "USO_UNSAFE_METHOD_SYNCHRONIZATION",
      justification =
          "Agent-internal pathway object; instances do not escape to application code that could synchronize on the monitor.")
  public synchronized String encode() throws IOException {
    if (!started) {
      throw new IllegalStateException("Context must be started to encode");
    }

    outputBuffer.clear();
    outputBuffer.writeLongLE(hash);

    long pathwayStartMillis = TimeUnit.NANOSECONDS.toMillis(pathwayStartNanos);
    VarEncodingHelper.encodeSignedVarLong(outputBuffer, pathwayStartMillis);

    long edgeStartMillis =
        pathwayStartMillis
            + TimeUnit.NANOSECONDS.toMillis(edgeStartNanoTicks - pathwayStartNanoTicks);

    VarEncodingHelper.encodeSignedVarLong(outputBuffer, edgeStartMillis);
    if (transactionId != 0) {
      outputBuffer.writeByte(TRANSACTION_MARKER);
      outputBuffer.writeLongLE(transactionId);
    }
    byte[] base64 = Base64.getEncoder().encode(outputBuffer.trimmedCopy());
    return new String(base64, ISO_8859_1);
  }

  @Override
  @SuppressFBWarnings(
      value = "USO_UNSAFE_METHOD_SYNCHRONIZATION",
      justification =
          "Agent-internal pathway object; instances do not escape to application code that could synchronize on the monitor.")
  public synchronized String toString() {
    if (started) {
      return "PathwayContext[ Hash "
          + Long.toUnsignedString(hash)
          + ", Start: "
          + pathwayStartNanos
          + ", StartTicks: "
          + pathwayStartNanoTicks
          + ", Edge Start Ticks: "
          + edgeStartNanoTicks
          + ", objectHashcode:"
          + hashCode()
          + "]";
    } else {
      return "PathwayContext [Not Started]";
    }
  }

  private static class PathwayContextExtractor implements BiConsumer<String, String> {
    private final TimeSource timeSource;
    private final String serviceNameOverride;
    private DefaultPathwayContext extractedContext;

    PathwayContextExtractor(TimeSource timeSource, String serviceNameOverride) {
      this.timeSource = timeSource;
      this.serviceNameOverride = serviceNameOverride;
    }

    @Override
    public void accept(String key, String value) {
      if (value != null && PROPAGATION_KEY_BASE64.equalsIgnoreCase(key)) {
        try {
          DefaultPathwayContext decoded = decode(timeSource, serviceNameOverride, value);
          if (decoded != null) {
            extractedContext = decoded;
          }
        } catch (Throwable ignored) {
        }
      }
    }
  }

  static <C> DefaultPathwayContext extract(
      C carrier, CarrierVisitor<C> getter, TimeSource timeSource, String serviceNameOverride) {
    PathwayContextExtractor extractor =
        new PathwayContextExtractor(timeSource, serviceNameOverride);
    getter.forEachKeyValue(carrier, extractor);
    if (extractor.extractedContext == null) {
      log.debug("No context extracted");
    } else {
      log.debug("Extracted context: {} ", extractor.extractedContext);
    }
    return extractor.extractedContext;
  }

  /**
   * Decodes a Base64-encoded pathway context, or returns {@code null} if {@code base64} is too
   * long, isn't valid Base64 or is too short to hold a context.
   */
  @Nullable
  protected static DefaultPathwayContext decode(
      TimeSource timeSource, String serviceNameOverride, String base64) throws IOException {
    // valid Base64 is ASCII, so checking chars before converting matches the byte limit
    if (base64.length() > MAX_ENCODED_LENGTH) {
      return null;
    }
    byte[] bytes = Base64Decoding.decode(base64.getBytes(UTF_8));
    if (bytes == null || bytes.length < MIN_DECODED_LENGTH) {
      return null;
    }
    ByteArrayInput input = ByteArrayInput.wrap(bytes);

    long hash = input.readLongLE();

    long pathwayStartMillis = VarEncodingHelper.decodeSignedVarLong(input);
    long pathwayStartNanos = TimeUnit.MILLISECONDS.toNanos(pathwayStartMillis);

    // Convert the start time to the current JVM's nano clock
    long nowNanos = timeSource.getCurrentTimeNanos();
    long nanosSinceStart = nowNanos - pathwayStartNanos;
    long nowNanoTicks = timeSource.getNanoTicks();
    long pathwayStartNanoTicks = nowNanoTicks - nanosSinceStart;

    long edgeStartMillis = VarEncodingHelper.decodeSignedVarLong(input);
    long edgeStartNanoTicks =
        pathwayStartNanoTicks + TimeUnit.MILLISECONDS.toNanos(edgeStartMillis - pathwayStartMillis);

    return new DefaultPathwayContext(
        timeSource,
        pathwayStartNanos,
        pathwayStartNanoTicks,
        edgeStartNanoTicks,
        hash,
        decodeTransactionId(input),
        serviceNameOverride);
  }

  private static long decodeTransactionId(ByteArrayInput input) {
    try {
      if (input.hasRemaining() && input.readByte() == TRANSACTION_MARKER) {
        return input.readLongLE();
      }
    } catch (IOException ignored) {
    }
    return 0;
  }

  private static long aggregationHash(DataStreamsTags tags, long pathwayHash) {
    return FNV64Hash.continueHash(
        tags.getAggregationHash(), DataStreamsTags.longToBytes(pathwayHash), FNV64Hash.Version.v1);
  }

  private long generatePathwayHash(long nodeHash, long parentHash) {
    outputBuffer.clear();
    outputBuffer.writeLongLE(nodeHash);
    outputBuffer.writeLongLE(parentHash);
    return FNV64Hash.generateHash(outputBuffer.backingArray(), 0, 16, FNV64Hash.Version.v1);
  }
}
