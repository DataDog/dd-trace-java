package datadog.trace.test.agent.decoder.v1.raw;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Streaming-string table that fails decoding when a string is sent inline a second time.
 *
 * <p>The Agent rejects such a payload (or, in 7.86.0 and earlier, silently misaligns every later
 * index), so a test decoding a tracer payload should fail too rather than accept it.
 */
final class DuplicateRejectingStringTable {
  private final List<String> entries = new ArrayList<>();
  private final Set<String> seen = new HashSet<>();

  DuplicateRejectingStringTable() {
    // Index 0 is reserved for the empty string.
    add("");
  }

  void add(String value) {
    if (!seen.add(value)) {
      throw new IllegalArgumentException("Duplicate inline streaming string: " + value);
    }
    entries.add(value);
  }

  int size() {
    return entries.size();
  }

  String get(int index) {
    return entries.get(index);
  }
}
