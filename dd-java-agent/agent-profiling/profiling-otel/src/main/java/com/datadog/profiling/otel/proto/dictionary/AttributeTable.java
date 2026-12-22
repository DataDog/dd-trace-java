package com.datadog.profiling.otel.proto.dictionary;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Attribute deduplication table for OTLP profiles. Index 0 is reserved for the null/unset
 * attribute. Attributes are string-valued key-value pairs with optional unit.
 */
public final class AttributeTable {

  /** Attribute entry stored in the table; also serves as the lookup key. */
  public static final class AttributeEntry {
    public final int keyIndex;
    public final String value;
    public final int unitIndex;

    AttributeEntry(int keyIndex, String value, int unitIndex) {
      this.keyIndex = keyIndex;
      this.value = value;
      this.unitIndex = unitIndex;
    }

    @Override
    public boolean equals(Object o) {
      if (this == o) return true;
      if (o == null || getClass() != o.getClass()) return false;
      AttributeEntry that = (AttributeEntry) o;
      return keyIndex == that.keyIndex
          && unitIndex == that.unitIndex
          && Objects.equals(value, that.value);
    }

    @Override
    public int hashCode() {
      return Objects.hash(keyIndex, value, unitIndex);
    }
  }

  private final List<AttributeEntry> attributes;
  private final Map<AttributeEntry, Integer> attributeToIndex;

  public AttributeTable() {
    attributes = new ArrayList<>();
    attributeToIndex = new HashMap<>();
    // Index 0 is reserved for null/unset attribute
    attributes.add(new AttributeEntry(0, "", 0));
  }

  public int internString(int keyIndex, String value, int unitIndex) {
    if (keyIndex == 0) {
      return 0;
    }
    AttributeEntry key = new AttributeEntry(keyIndex, value, unitIndex);
    Integer existing = attributeToIndex.get(key);
    if (existing != null) {
      return existing;
    }

    int index = attributes.size();
    attributes.add(key);
    attributeToIndex.put(key, index);
    return index;
  }

  public AttributeEntry get(int index) {
    return attributes.get(index);
  }

  public int size() {
    return attributes.size();
  }

  /** Resets the table to its initial state with only the null attribute at index 0. */
  public void reset() {
    attributes.clear();
    attributeToIndex.clear();
    attributes.add(new AttributeEntry(0, "", 0));
  }
}
