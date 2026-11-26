package datadog.trace.core;

import datadog.trace.bootstrap.instrumentation.api.TagDerivations;
import java.util.Arrays;
import javax.annotation.Nullable;

/**
 * A finished span's derived tags, captured so they can be computed later on another thread without
 * the span: the formula table, the value of every tag its {@link TagDerivations.CapturePlan} names,
 * and the span's three fields. The span itself can then be collected young; only the captured
 * values, which the span had already allocated, stay reachable.
 *
 * <p>The capturing thread runs no formula. The reading thread runs each one at most once, on its
 * first {@link #get}, exactly as the span would have: an explicit value wins, and a formula may
 * read another derived tag. Not thread-safe: hand it to one reader.
 */
public final class DetachedDerivations extends DerivedTagState.FinalPass {
  private final long[] ids;
  private final Object[] values;
  private final String serviceName;
  private final CharSequence integrationName;
  private final CharSequence serviceNameSource;

  /** Formula outputs, in the order produced; at most a few. */
  private long[] outIds;

  private Object[] outValues;
  private int outCount;

  DetachedDerivations(
      TagDerivations table,
      long[] ids,
      Object[] values,
      String serviceName,
      CharSequence integrationName,
      CharSequence serviceNameSource) {
    this.ids = ids;
    this.values = values;
    this.serviceName = serviceName;
    this.integrationName = integrationName;
    this.serviceNameSource = serviceNameSource;
    bind(table);
  }

  /** The tag's value as the span would have read it, running its formula on first use. */
  @Nullable
  public String getDerivedString(long tagId) {
    return getString(tagId);
  }

  @Override
  Object storedValue(long tagId) {
    for (int i = 0; i < outCount; ++i) {
      if (outIds[i] == tagId) {
        return outValues[i];
      }
    }
    for (int i = 0; i < ids.length; ++i) {
      if (ids[i] == tagId) {
        return values[i];
      }
    }
    return null;
  }

  @Override
  void storeDerived(long tagId, Object value) {
    if (outIds == null) {
      outIds = new long[3]; // peer service writes up to three
      outValues = new Object[3];
    } else if (outCount == outIds.length) {
      outIds = Arrays.copyOf(outIds, outCount << 1);
      outValues = Arrays.copyOf(outValues, outCount << 1);
    }
    outIds[outCount] = tagId;
    outValues[outCount++] = value;
  }

  @Override
  String ownerServiceName() {
    return serviceName;
  }

  @Override
  CharSequence ownerIntegrationName() {
    return integrationName;
  }

  @Override
  CharSequence ownerServiceNameSource() {
    return serviceNameSource;
  }
}
