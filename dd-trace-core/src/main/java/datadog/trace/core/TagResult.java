package datadog.trace.core;

import datadog.trace.api.KnownTagCodec;
import datadog.trace.api.TagLookup;
import datadog.trace.bootstrap.instrumentation.api.TagDerivations;
import java.util.Arrays;
import javax.annotation.Nullable;

/**
 * A span's values for a {@link TagLookup}, captured in one locked read so they can be read later on
 * another thread, without the span: the span can be collected young while the result waits in a
 * queue. Derived tags aren't computed at capture: their formulas' inputs are captured instead, and
 * each formula runs on the reader's first {@link #getString} of a tag it produces.
 *
 * <p>Consumers extend it with their own context, set in their constructor after {@code super}, so
 * every field is final; {@link D1} and {@link D2} are ready-made for simple cases. Every method
 * here is final and the constructor calls nothing a subclass overrides.
 *
 * <p>Rules: one reader; writes to the span after capture aren't seen; a formula that didn't declare
 * its inputs runs at capture instead, on the capturing thread.
 */
public abstract class TagResult {
  private static final String[] NONE = new String[0];
  private static final int MAX_PLANS = 8;

  private static final ThreadLocal<DetachedDerivations> EVALUATOR =
      ThreadLocal.withInitial(DetachedDerivations::new);

  private final Plan plan;
  @Nullable private final String[] values;
  private final String serviceName;
  private final CharSequence serviceNameSource;

  protected TagResult(CoreSpan<?> span, TagLookup lookup) {
    Object lock = span.tagLock();
    synchronized (lock != null ? lock : span) {
      TagDerivations table = span.derivationsTable();
      Plan plan = planFor(lookup, table != null ? table : TagDerivations.EMPTY);
      this.plan = plan;
      this.values =
          plan.eager
              ? span.unsafeGetTagStrings(plan.read, null)
              : span.unsafeGetStoredTagStrings(plan.read, null);
      this.serviceName = span.getServiceName();
      this.serviceNameSource = span.getServiceNameSource();
    }
  }

  /**
   * The value of slot {@code slot} of the lookup this result was captured for, as reading it from
   * the span at capture would have returned: stored, else computed by its formula, here.
   */
  @Nullable
  public final String getString(int slot) {
    String[] values = this.values;
    String value = values == null ? null : values[slot];
    if (value != null) {
      return value;
    }
    TagDerivations table = plan.table;
    long tagId = plan.ids[slot];
    if (table == null || tagId == 0 || !table.mayProduce(tagId)) {
      return null;
    }
    DetachedDerivations evaluator = EVALUATOR.get();
    if (evaluator.boundTo != this) {
      evaluator.reset(
          table, plan.ids, values == null ? NONE : values, serviceName, null, serviceNameSource);
      evaluator.boundTo = this;
    }
    return evaluator.getDerivedString(tagId);
  }

  public final String serviceName() {
    return serviceName;
  }

  public final CharSequence serviceNameSource() {
    return serviceNameSource;
  }

  /** A result carrying one context value. */
  public static class D1<C1> extends TagResult {
    private final C1 c1;

    public D1(CoreSpan<?> span, TagLookup lookup, C1 c1) {
      super(span, lookup);
      this.c1 = c1;
    }

    public final C1 c1() {
      return c1;
    }
  }

  /** A result carrying two context values. */
  public static class D2<C1, C2> extends D1<C1> {
    private final C2 c2;

    public D2(CoreSpan<?> span, TagLookup lookup, C1 c1, C2 c2) {
      super(span, lookup, c1);
      this.c2 = c2;
    }

    public final C2 c2() {
      return c2;
    }
  }

  /**
   * How to capture a lookup from spans with one formula table: the lookup's tags, then any formula
   * inputs it lacks. Shared by every span with that table; cached on the lookup.
   */
  static final class Plan {
    final TagDerivations key;
    final TagLookup read;
    final long[] ids;

    /** The formulas to run on read, or null when no slot is derived. */
    @Nullable final TagDerivations table;

    /** A slot's formula didn't declare its inputs: derive at capture instead. */
    final boolean eager;

    Plan(TagDerivations key, TagLookup read, @Nullable TagDerivations table, boolean eager) {
      this.key = key;
      this.read = read;
      this.table = table;
      this.eager = eager;
      long[] ids = new long[read.size()];
      for (int i = 0; i < ids.length; ++i) {
        ids[i] = read.id(i);
      }
      this.ids = ids;
    }
  }

  static Plan planFor(TagLookup lookup, TagDerivations table) {
    Plan[] plans = (Plan[]) lookup.planCache();
    if (plans != null) {
      for (Plan plan : plans) {
        if (plan.key == table) {
          return plan;
        }
      }
    }
    Plan plan = build(lookup, table);
    Plan[] next;
    if (plans == null) {
      next = new Plan[] {plan};
    } else if (plans.length < MAX_PLANS) {
      next = Arrays.copyOf(plans, plans.length + 1);
      next[plans.length] = plan;
    } else {
      next = Arrays.copyOfRange(plans, 1, plans.length + 1); // drop the oldest
      next[plans.length - 1] = plan;
    }
    lookup.planCache(next);
    return plan;
  }

  private static Plan build(TagLookup lookup, TagDerivations table) {
    if (table.isEmpty()) {
      return new Plan(table, lookup, null, false);
    }
    long[] wanted = new long[lookup.size()];
    int n = 0;
    for (int i = 0; i < lookup.size(); ++i) {
      if (lookup.id(i) != 0) {
        wanted[n++] = lookup.id(i);
      }
    }
    TagDerivations.CapturePlan capture = table.capturePlan(Arrays.copyOf(wanted, n));
    if (capture == null) {
      return new Plan(table, lookup, table, true);
    }
    if (!capture.hasFormulas()) {
      return new Plan(table, lookup, null, false);
    }
    String[] names = new String[lookup.size() + capture.ids().length];
    int count = 0;
    for (int i = 0; i < lookup.size(); ++i) {
      names[count++] = lookup.name(i);
    }
    for (long id : capture.ids()) {
      boolean present = false;
      for (int i = 0; i < lookup.size(); ++i) {
        if (lookup.id(i) == id) {
          present = true;
          break;
        }
      }
      if (!present) {
        names[count++] = KnownTagCodec.nameOf(id);
      }
    }
    TagLookup read = count == lookup.size() ? lookup : TagLookup.of(Arrays.copyOf(names, count));
    return new Plan(table, read, table, false);
  }
}
