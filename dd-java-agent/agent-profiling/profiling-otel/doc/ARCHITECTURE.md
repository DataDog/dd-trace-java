# OTLP Profiles Writer - Architecture & Implementation Journal

## Overview

This module provides a JFR to OTLP/profiles format converter. It reads JFR recordings via the `RecordingData` abstraction and produces OTLP-compliant profile data in both binary protobuf and JSON formats.

## OTLP Profiles Format

Based on: https://github.com/open-telemetry/opentelemetry-proto/blob/main/opentelemetry/proto/profiles/v1development/profiles.proto

### Key Architectural Concepts

1. **Dictionary-based Compression**: OTLP profiles use shared dictionary tables to minimize wire size. All repeated data (strings, functions, locations, stacks, links, attributes) is stored once in dictionary tables and referenced by integer indices.

2. **Index 0 Semantics**: In all dictionary tables, index 0 is reserved for "null/unset" values. Index 0 should never be dereferenced - it represents the absence of a value.

3. **Sample Identity**: A sample's identity is the tuple `{stack_index, set_of(attribute_indices), link_index}`. Samples with the same identity should be aggregated.

### Message Hierarchy

```
ProfilesData
├── dictionary: ProfilesDictionary (shared across all profiles)
│   ├── string_table[]      - interned strings (used for function names, filenames,
│   │                         attribute keys, attribute units, value type names, etc.)
│   ├── function_table[]    - function metadata (nameIndex, systemNameIndex, filenameIndex → string_table)
│   ├── location_table[]    - stack frame locations (functionIndex → function_table)
│   ├── mapping_table[]     - binary/library mappings
│   ├── stack_table[]       - call stacks (arrays of locationIndex → location_table)
│   ├── link_table[]        - trace context links (traceId, spanId as raw bytes)
│   └── attribute_table[]   - key-value attributes (keyIndex, unitIndex → string_table;
│                             string values stored as raw strings, NOT indices)
│
└── resource_profiles[]
    └── scope_profiles[]
        └── profiles[]
            ├── sample_type: ValueType (type, unit → string_table)
            ├── period_type: ValueType (type, unit → string_table)
            ├── samples[]
            │   ├── stack_index      -> stack_table
            │   ├── attribute_indices[] -> attribute_table
            │   ├── link_index       -> link_table
            │   ├── values[]
            │   └── timestamps_unix_nano[]
            └── time_unix_nano, duration_nano, profile_id, etc.
```

## Package Structure

```
com.datadog.profiling.otel/
├── dictionary/           # Dictionary table implementations
│   ├── StringTable       # String interning
│   ├── FunctionTable     # Function deduplication
│   ├── LocationTable     # Stack frame deduplication
│   ├── StackTable        # Call stack deduplication
│   ├── LinkTable         # Trace link deduplication
│   └── AttributeTable    # Attribute deduplication
│
├── proto/                # Protobuf encoding
│   ├── ProtobufEncoder   # Wire format encoder
│   └── OtlpProtoFields   # Field number constants
│
├── jfr/                  # JFR event type definitions
│   ├── ExecutionSample   # CPU profiling (datadog.ExecutionSample)
│   ├── MethodSample      # Wall-clock profiling (datadog.MethodSample)
│   ├── ObjectSample      # Allocation profiling (datadog.ObjectSample)
│   ├── JavaMonitorEnter  # Lock contention (jdk.JavaMonitorEnter)
│   ├── JavaMonitorWait   # Monitor wait (jdk.JavaMonitorWait)
│   ├── JfrStackTrace     # Stack trace container
│   ├── JfrStackFrame     # Individual stack frame
│   ├── JfrMethod         # Method descriptor
│   └── JfrClass          # Class descriptor
│
├── JfrToOtlpConverter    # Main converter (JFR -> OTLP)
└── test/
    ├── JfrTools          # Test utilities for synthetic JFR event creation
    └── validation/       # OTLP profile validation utilities
        ├── OtlpProfileValidator
        └── ValidationResult
```

## JFR Event to OTLP Mapping

| JFR Event Type | OTLP Profile Type | Value Type | Unit |
|----------------|-------------------|------------|------|
| `datadog.ExecutionSample` | cpu | count | samples |
| `datadog.MethodSample` | wall | count | samples |
| `datadog.ObjectSample` | alloc-samples | bytes | bytes |
| `jdk.JavaMonitorEnter` | lock-contention | duration | nanoseconds |
| `jdk.JavaMonitorWait` | lock-contention | duration | nanoseconds |

## Implementation Details

### Core Infrastructure

#### Dictionary Tables

All dictionary tables follow a common pattern:
- Index 0 reserved for null/unset (pre-populated in constructor)
- `intern()` method returns existing index or adds new entry
- `get()` method retrieves entry by index
- `reset()` method clears table to initial state
- HashMap-based deduplication for O(1) lookup

**StringTable**: Simple string interning. Null and empty strings map to index 0.

**FunctionTable**: Functions identified by composite key (nameIndex, systemNameIndex, filenameIndex, startLine). All indices reference StringTable.

**LocationTable**: Locations represent stack frames. Key is (mappingIndex, address, functionIndex, line, column). Supports multiple Line entries for inlined functions.

**StackTable**: Stacks are arrays of location indices. Uses Arrays.hashCode/equals for array-based key comparison. Makes defensive copies of input arrays.

**LinkTable**: Links connect samples to trace spans. Stores 16-byte traceId and 8-byte spanId, interned from 64-bit DD trace/span IDs.

**AttributeTable**: String-valued attributes keyed on (keyIndex, value, unitIndex). Important: Per OTLP spec, attribute keys and units are stored as indices into StringTable, but string VALUES are stored as raw String objects (not indices). This matches the protobuf `AnyValue.string_value` field which holds raw strings. Only the keyIndex and unitIndex reference the StringTable.

#### ProtobufEncoder

Hand-coded protobuf wire format encoder without external dependencies:

- **Wire Types**: VARINT (0), FIXED64 (1), LENGTH_DELIMITED (2)
- **Varint Encoding**: Variable-length integers, 7 bits per byte, MSB indicates continuation
- **Fixed Encoding**: Little-endian for fixed64
- **Length-Delimited**: Length prefix (varint) followed by content
- **Nested Messages**: Written to a reusable child buffer to compute length first

Key methods:
- `writeVarint()`, `writeFixed64()`
- `writeTag()` - combines field number and wire type
- `writeString()`, `writeBytes()` - length-delimited
- `writeNestedMessage()` - for sub-messages
- `writePackedVarintField()`, `writePackedFixed64Field()` - for repeated fields

#### OtlpProtoFields

Constants for all OTLP protobuf field numbers, organized by message type. Enables type-safe field references without magic numbers.

### JFR Parsing & Event Conversion

#### TypedJafarParser Integration

Uses the typed JafarParser API (from `io.btrace:jafar-parser`) for efficient JFR event parsing. The typed parser generates implementations at runtime for interfaces annotated with `@JfrType`.

**JFR Type Interfaces** (`com.datadog.profiling.otel.jfr`):

Each interface maps to a specific JFR event type (see [Stack Trace Deduplication](#stack-trace-deduplication) for an example).

Supporting types for stack trace traversal:
- `JfrStackTrace` - contains array of `JfrStackFrame`
- `JfrStackFrame` - references `JfrMethod`, line number, bytecode index
- `JfrMethod` - references `JfrClass`, method name, descriptor
- `JfrClass` - class name, package info

#### JfrToOtlpConverter

Main converter class that:

1. **Parses JFR files** using `TypedJafarParser`:
   - Streams are copied to a temp file first (parser requires file path)
   - Registers handlers for each event type
   - Runs parser to process all events

2. **Builds dictionary tables** during parsing:
   - Strings → `StringTable`
   - Methods → `FunctionTable`
   - Stack frames → `LocationTable`
   - Call stacks → `StackTable`
   - Trace context → `LinkTable`
   - Sample type labels → `AttributeTable`

3. **Encodes output** using `ProtobufEncoder`:
   - Encodes the profiles, one per sample type, with samples referencing the dictionary
   - Then encodes the shared dictionary (ProfilesDictionary)
   - Outputs binary protobuf format

#### Trace Context Integration

For events with span context (ExecutionSample, MethodSample, ObjectSample):
- Extracts `spanId` and `localRootSpanId` from JFR event
- Creates Link entry in `LinkTable`
- Links samples to originating trace spans

### JSON Output

The converter supports both binary protobuf and JSON text output via the `Kind` enum (`PROTO`, `JSON`, `JSON_PRETTY`):

```java
// Convert to protobuf (default)
byte[] protobuf = converter.addFile(jfrFile, start, end).convert();

// Convert to JSON
byte[] json = converter.addFile(jfrFile, start, end).convert(Kind.JSON);
```

**JSON Encoding Implementation**:
- Uses DataDog's `JsonWriter` component (`components/json`)
- Produces human-readable JSON matching the OTLP protobuf structure (see [CLI.md](CLI.md#inspecting-json-output) for an example)
- Binary IDs (trace_id, span_id, profile_id) encoded as hex strings
- Dictionary tables fully serialized in the `dictionary` section
- Samples reference dictionary entries by index (same as protobuf)

**Test Infrastructure** - `JfrTools.java`:
- Utility methods for creating synthetic JFR events in tests
- `writeEvent()` - Ensures all events have required `startTime` field
- `putStackTrace()` - Constructs proper JFR stack trace structures from `StackTraceElement[]` arrays
- Builds JFR type hierarchy: `{ frames: StackFrame[], truncated: boolean }`

**Memory Limitations** - JMC Writer API:
- The JMC JFR Writer API has memory constraints when creating large synthetic recordings
- Empirically, ~1000-2000 events with complex stack traces is the practical limit on a ~1GiB heap
- Tests are designed to work within these constraints while still validating deduplication and performance characteristics

### Performance Benchmarking

JMH microbenchmarks live in `src/jmh/java/com/datadog/profiling/otel/benchmark/`. See [BENCHMARKS.md](BENCHMARKS.md) for the benchmark catalogue, how to run and profile them, and measured results.

Key insight from profiling: dictionary operations account for only ~1-2% of runtime. The dominant factor is O(n) frame processing with stack depth, which motivated the stack trace caching below.

### Stack Trace Deduplication

Real-world profiling workloads exhibit 70-90% stack trace duplication (hot paths executed repeatedly). Resolving every frame of every stack trace (string, function and location interning per frame) wastes most of that work.

JFR internally stores stack traces in constant pools - identical stacks share the same constant pool ID. The event interfaces expose this ID via Jafar's `@JfrField(raw = true)` annotation next to the lazily resolved stack trace:

```java
@JfrType("datadog.ExecutionSample")
public interface ExecutionSample {
  @JfrField("stackTrace")
  JfrStackTrace stackTrace();           // Resolved stack trace (lazy)

  @JfrField(value = "stackTrace", raw = true)
  long stackTraceId();                   // JFR constant pool ID (immediate)

  // ... other fields
}
```

The converter passes the stack trace as a `Supplier` (`event::stackTrace`) together with the ID and checks a cache first, so the stack trace is only resolved on a cache miss. Constant pool IDs are only unique within a chunk, so the stack cache is keyed on `(stackTraceId, chunk ordinal)` and a frame cache on `(methodId, chunk ordinal, lineNumber)`; both use the boxing-free `LongKeyIntMap` and are cleared on `reset()`. The cache is an internal optimization: the output is identical with or without it.

### Original Payload Support

The OTLP profiles `original_payload_format` (field 9) and `original_payload` (field 10) fields carry the source JFR recording(s) for debugging and compliance purposes ([profiles.proto v1development](https://github.com/open-telemetry/opentelemetry-proto/blob/main/opentelemetry/proto/profiles/v1development/profiles.proto#L337)).

**Note**: The OTLP spec recommends this feature be **disabled by default** due to payload size considerations. It is intended for debugging OTLP content and compliance verification, not routine production use.

```java
// Disabled by default per OTLP spec recommendation; the setting persists across conversions
converter.setIncludeOriginalPayload(true)
  .addFile(Paths.get("recording1.jfr"), start1, end1)
  .addFile(Paths.get("recording2.jfr"), start2, end2)
  .convert();
// original_payload = [recording1.jfr bytes][recording2.jfr bytes], original_payload_format = "jfr"
```

**Key Features:**

1. **Zero-Copy Streaming** - JFR recordings are streamed directly into protobuf output:
   - Single file: Direct file `InputStream`
   - Multiple files: `SequenceInputStream` chains files together (lazily opened)
   - `ProtobufEncoder.writeBytesField(int, InputStream, long)` streams data in 8KB chunks and closes the stream

2. **Uber-JFR Concatenation** - JFR format supports concatenation natively (multiple chunks in sequence), so multiple recordings are concatenated into a single payload.

3. **Total size calculated upfront** - Protobuf length-delimited encoding requires the size before the data; `Files.size()` reads filesystem metadata only.

Tests (`JfrToOtlpConverterSmokeTest`) validate the payload by output size: with `original_payload` included, the output must be at least as large as the source JFR file(s).

### OTLP Compatibility Testing & Validation

#### Validation Rules

Based on [OTLP profiles.proto v1development](https://github.com/open-telemetry/opentelemetry-proto/blob/main/opentelemetry/proto/profiles/v1development/profiles.proto):

1. **Index 0 Semantics**: All dictionary tables must have index 0 reserved for null/unset values
2. **No Duplicates**: Dictionary entries should be unique by value
3. **No Orphans**: Unreferenced dictionary items should not exist
4. **Sample Identity**: `{stack_index, set_of(attribute_indices), link_index}` tuple defines sample uniqueness
5. **Timestamp Consistency**: Sample timestamps must fall within profile time bounds `[time_unix_nano, time_unix_nano + duration_nano)`
6. **Valid References**: All sample indices must reference valid dictionary entries
7. **Non-zero Trace Context**: Link trace/span IDs must be non-zero when present

#### Validation Utilities

In `src/test/java/com/datadog/profiling/otel/validation/`:

1. **`OtlpProfileValidator.java`** - `validateDictionaries()` checks index 0 semantics, uniqueness, and reference integrity across all dictionary tables and returns a detailed `ValidationResult`
2. **`ValidationResult.java`** - Pass/fail status, errors, warnings and a human-readable report
3. **`OtlpProfileValidatorTest.java`** - Unit tests for the validator

#### External Tool Integration (Optional Tests)

- **`ProfcheckValidationTest`** - validates converter output with protoc and OpenTelemetry's `profcheck` in Docker (see [PROFCHECK_INTEGRATION.md](PROFCHECK_INTEGRATION.md))
- **`OtlpCollectorValidationTest`** - uses Testcontainers to send generated profiles to a real `otel/opentelemetry-collector-contrib` (OTLP HTTP receiver on port 4318, configured by `otel-collector-config.yaml`); no 5xx errors = valid protobuf structure

Both require Docker and are disabled by default:

```bash
# Run OTLP validation tests (requires Docker)
./gradlew :dd-java-agent:agent-profiling:profiling-otel:test -PrunOtlpValidation

# Regular tests (validation tests automatically skipped)
./gradlew :dd-java-agent:agent-profiling:profiling-otel:test
```

**Note**: OTLP profiles is in Development maturity, so the collector may return 404 (endpoint not implemented) or accept data without full processing. The tests validate protobuf structure correctness regardless of collector profile support status.

## Testing Strategy

- **Unit Tests**: `ProtobufEncoderTest` (wire format), dictionary table tests (`StringTableTest`, `FunctionTableTest`, `StackTableTest`, `LinkTableTest`), `LongKeyIntMapTest`, `OtlpProtoFieldsTest` (field numbers checked against the vendored `.proto` files)
- **Integration Tests**: `JfrToOtlpConverterSmokeTest` (full conversion of synthetic JFR recordings: all event types, mixed and multi-file recordings, large-scale and random-depth stacks, protobuf and JSON output, original payload), `JfrToOtlpConverterDeduplicationTest` (exact dictionary table sizes via reflection), `JfrToOtlpConverterLifecycleTest` (file/recording ownership, time bounds, encoding edge cases), `JfrToOtlpConverterResourceAttributesTest`, `JfrToOtlpConverterCLITest`
- **Validation Tests**: `OtlpProfileValidatorTest`, plus the optional Docker-based tests above
- **Performance Benchmarks**: see [BENCHMARKS.md](BENCHMARKS.md)

Tests focus on **behavior over implementation** by validating observable outcomes (deduplication, encoding correctness, OTLP compliance) rather than internal mechanics.

## Dependencies

- `jafar-parser` - JFR parsing library (snapshot from Sonatype)
- `internal-api` - RecordingData abstraction
- `components:json` - DataDog's JSON serialization component (for JSON output)
- `libs.bundles.jmc` - JMC libraries for test JFR creation (test scope)
- `libs.bundles.junit5` - Testing framework (test scope)
- `libs.jmc.flightrecorder.writer` - JMC JFR writer API for test recording generation (test scope)
