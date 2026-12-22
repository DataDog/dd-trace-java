# Profcheck Integration Analysis

This document analyzes the feasibility of integrating OpenTelemetry's `profcheck` tool for validating OTLP profiles produced by our JFR-to-OTLP converter.

## What is Profcheck?

**Profcheck** is an OpenTelemetry conformance checker for the OTLP Profiles format, maintained in https://github.com/open-telemetry/sig-profiling under `profcheck/`. `docker/Dockerfile.profcheck` builds it from a pinned `main` commit (`SIG_PROFILING_COMMIT`).

### Key Features

The tool validates:
- **Dictionary tables**: All tables (mapping, location, function, link, string, attribute, stack)
- **Index validity**: Ensures all indices reference valid entries
- **Reference integrity**: Checks cross-references between data structures
- **Sample consistency**: Validates sample values and timestamps
- **Time range boundaries**: Verifies timestamps are within profile time range
- **Data completeness**: Ensures required fields are present

### How It Works

```bash
# Simple CLI tool
profcheck <protobuf-file>

# Reads binary protobuf ProfilesData
# Runs comprehensive validation
# Outputs: "conformance checks passed" or detailed errors
```

## Integration Feasibility: **HIGH** ✅

### Pros

1. **Simple CLI Interface**
   - Single command: `profcheck <file>`
   - Reads standard protobuf files (our converter already produces these)
   - Clear pass/fail output with detailed error messages

2. **No Code Changes Required**
   - Written in Go, runs as standalone binary
   - Works with our existing protobuf output
   - Can be integrated into CI/CD pipeline

3. **Comprehensive Validation**
   - Checks all dictionary tables
   - Validates index references
   - Ensures spec compliance
   - Currently in active development with OTLP community

4. **Easy to Adopt**
   - Build with `go build -o profcheck ./cmd/profcheck`, then run `profcheck output.pb` on converter output

### Cons

1. **Unstable Upstream**
   - Tracks the `v1development` OTLP profiles protos, which still change incompatibly
   - The pinned profcheck commit must match the proto version `OtlpProtoFields` targets
   - Need to track upstream changes

2. **Go Dependency**
   - Requires Go toolchain to build
   - Need to vendor or download pre-built binary
   - Cross-platform build considerations

3. **Limited Scope**
   - Only validates structure, not semantics
   - Doesn't validate actual profiling data correctness
   - Won't catch domain-specific issues (e.g., invalid stack traces)

## Recommended Integration Approach

### Phase 1: Docker-Based Testing (✅ IMPLEMENTED)

Profcheck is now available as a **Docker-based validation tool**:

```bash
# Convert JFR to OTLP
./gradlew :dd-java-agent:agent-profiling:profiling-otel:convertJfr \
  --args="recording.jfr output.pb"

# Build profcheck Docker image (one-time)
./gradlew :dd-java-agent:agent-profiling:profiling-otel:buildProfcheck

# Validate with profcheck
./gradlew :dd-java-agent:agent-profiling:profiling-otel:validateOtlp \
  -PotlpFile=output.pb
```

**OR use Docker directly**:

```bash
# Build once (from project root)
docker build -f docker/Dockerfile.profcheck -t profcheck:latest .

# Validate
docker run --rm -v $(pwd):/data:ro profcheck:latest /data/output.pb
```

**Benefits**:
- ✅ No Go installation required
- ✅ Reproducible environment
- ✅ Works on any platform with Docker
- ✅ Easy to integrate into CI/CD

### Phase 2: CI/CD Integration

Once profcheck is merged upstream, run it in CI (e.g. a GitHub Actions job that builds profcheck with Go, converts a test JFR file via `convertJfr` and runs `profcheck` on the output).

### Phase 3: Test Integration (Long-term)

Run profcheck as part of `check`. `ProfcheckValidationTest` already validates synthetic recordings this way, gated behind `-PrunOtlpValidation` since it needs Docker.

## Current Implementation Gaps

Based on profcheck validation, our converter ensures:

1. ✅ **String table starts with empty string** (index 0)
2. ✅ **All indices are valid** (within bounds)
3. ✅ **Dictionary zero values** (first entry must be zero/empty)
4. ✅ **Time range consistency** (timestamps within profile bounds)
5. ⚠️  **Mapping table** (we don't currently populate mappings - binary/library information is optional per spec)

## Example Validation Output

### Valid Profile
```
$ profcheck output.pb
output.pb: conformance checks passed
```

### Invalid Profile
```
$ profcheck output.pb
output.pb: conformance checks failed: profile 0: sample[5]:
  timestamps_unix_nano[0]=1700000000 is outside profile time range
  [1700000100, 1700060100]
```

## Recommendations

1. **Manual Testing**: Use profcheck locally to validate converter output
2. **Track Upstream**: Bump `SIG_PROFILING_COMMIT` together with the pinned proto version
3. **CI Integration**: Run profcheck on every converter change once upstream stabilizes (see Phase 2)

## Conclusion

**YES, we can easily use profcheck to validate our OTLP profiles.** Start using profcheck manually now, integrate into CI after upstream PR merges.
