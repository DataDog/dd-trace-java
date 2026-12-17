package datadog.trace.bootstrap.instrumentation.api;

import datadog.trace.api.KnownTagCodec;
import java.util.ArrayList;
import java.util.Arrays;

/**
 * An immutable table of derived-tag formulas: for each formula, the known tags it produces. A span
 * gets its table from its {@link SpanPrototype}, layered over the tracer's base table.
 *
 * <p>Targets and inputs are known tags only, so a target's slot bit ({@link #slotBit}) can mark it
 * in {@link #mayProduce}, the one-AND check a span makes when a read misses its store.
 */
public final class TagDerivations {
  /** The table with no formulas. */
  public static final TagDerivations EMPTY =
      new TagDerivations(new long[0][], new long[0][], new TagsFormula[0]);

  /** The most formulas one table can hold: a span tracks each formula's state in one bit. */
  public static final int MAX_FORMULAS = 64;

  private final long[][] targets;

  /** For each formula, the known tags it reads, or null when it didn't declare them. */
  private final long[][] inputs;

  private final TagsFormula[] formulas;
  private final long targetMask;

  /**
   * The last {@link #capturePlan}, keyed by the identity of the wanted targets it was built for.
   */
  private volatile CapturePlan lastPlan;

  private TagDerivations(long[][] targets, long[][] inputs, TagsFormula[] formulas) {
    this.targets = targets;
    this.inputs = inputs;
    this.formulas = formulas;
    long mask = 0L;
    for (long[] group : targets) {
      for (long tagId : group) {
        mask |= slotBit(tagId);
      }
    }
    this.targetMask = mask;
  }

  /**
   * A known tag's slot bit, as the dense store uses it. Tags without a slot share bit 63.
   *
   * @param tagId a {@code KnownTags} id
   * @return the tag's bit
   */
  public static long slotBit(long tagId) {
    return 1L << KnownTagCodec.slotOf(tagId);
  }

  public static Builder builder() {
    return new Builder();
  }

  public boolean isEmpty() {
    return formulas.length == 0;
  }

  public int size() {
    return formulas.length;
  }

  /**
   * The targets of formula {@code index}. Callers must not modify the array.
   *
   * @param index a formula's index, below {@link #size}
   * @return the known-tag ids it produces
   */
  public long[] targets(int index) {
    return targets[index];
  }

  public TagsFormula formula(int index) {
    return formulas[index];
  }

  /**
   * The known tags formula {@code index} reads, or null if it didn't declare them. Callers must not
   * modify the array.
   */
  public long[] inputs(int index) {
    return inputs[index];
  }

  /**
   * What to capture from an owner so the formulas producing {@code wanted} can run later, on
   * another thread, without the owner: every tag those formulas read or produce, following formulas
   * that read another formula's targets. The owner's three fields are always captured.
   *
   * <p>Returns null when one of those formulas didn't declare its inputs, so it must run against
   * the owner itself. A plan with no formulas means no wanted tag is derived here.
   *
   * @param wanted known-tag ids a later reader wants; the same array instance on each call keeps
   *     the cached plan
   * @return the plan, or null if the formulas can't run detached
   */
  public CapturePlan capturePlan(long[] wanted) {
    CapturePlan plan = this.lastPlan;
    if (plan != null && plan.wanted == wanted) {
      return plan.detachable ? plan : null;
    }
    plan = buildPlan(wanted);
    this.lastPlan = plan;
    return plan.detachable ? plan : null;
  }

  private CapturePlan buildPlan(long[] wanted) {
    long[] ids = new long[8];
    int idCount = 0;
    long reached = 0L; // formula indexes reached
    long[] queue = wanted.clone();
    int head = 0;
    int tail = queue.length;
    while (head < tail) {
      long tagId = queue[head++];
      if (!mayProduce(tagId)) {
        continue;
      }
      int index = indexOf(tagId);
      if (index < 0 || (reached & (1L << index)) != 0L) {
        continue;
      }
      reached |= 1L << index;
      long[] in = inputs[index];
      if (in == null) {
        return new CapturePlan(wanted, null, 0L, false);
      }
      long[] more = new long[in.length + targets[index].length];
      System.arraycopy(in, 0, more, 0, in.length);
      System.arraycopy(targets[index], 0, more, in.length, targets[index].length);
      for (long id : more) {
        boolean seen = false;
        for (int i = 0; i < idCount; ++i) {
          if (ids[i] == id) {
            seen = true;
            break;
          }
        }
        if (seen) {
          continue;
        }
        if (idCount == ids.length) {
          ids = Arrays.copyOf(ids, idCount << 1);
        }
        ids[idCount++] = id;
        if (tail == queue.length) {
          queue = Arrays.copyOf(queue, Math.max(8, tail << 1));
        }
        queue[tail++] = id; // an input may itself be derived
      }
    }
    return new CapturePlan(wanted, Arrays.copyOf(ids, idCount), reached, true);
  }

  /**
   * The tags to capture for {@link #capturePlan}: their ids, and which formulas they feed.
   * Immutable and shared by every owner with the same table.
   */
  public static final class CapturePlan {
    final long[] wanted;
    private final long[] ids;
    private final long formulas;
    final boolean detachable;

    CapturePlan(long[] wanted, long[] ids, long formulas, boolean detachable) {
      this.wanted = wanted;
      this.ids = ids;
      this.formulas = formulas;
      this.detachable = detachable;
    }

    /** The known tags to capture, in a fixed order. Callers must not modify the array. */
    public long[] ids() {
      return ids;
    }

    /** Whether any wanted tag is derived at all; if not, there's nothing to defer. */
    public boolean hasFormulas() {
      return formulas != 0L;
    }
  }

  /**
   * Cheaply checks whether some formula may produce a tag. A clear bit is a definite no; a set bit
   * means look it up with {@link #indexOf}, since tags can share a slot.
   *
   * @param tagId a {@code KnownTags} id
   * @return false if no formula produces the tag
   */
  public boolean mayProduce(long tagId) {
    return (targetMask & slotBit(tagId)) != 0L;
  }

  /**
   * Finds the formula that produces a tag.
   *
   * @param tagId a {@code KnownTags} id
   * @return the formula's index, or -1 if none produces the tag
   */
  public int indexOf(long tagId) {
    for (int i = 0; i < targets.length; ++i) {
      for (long target : targets[i]) {
        if (target == tagId) {
          return i;
        }
      }
    }
    return -1;
  }

  /**
   * This table layered over {@code base}: a formula here replaces a base formula with the same
   * targets, as a method override replaces a superclass's.
   *
   * @param base the table this one extends
   * @return the combined table
   * @throws IllegalArgumentException if a formula here overlaps a base formula's targets without
   *     matching them exactly
   */
  public TagDerivations over(TagDerivations base) {
    if (base.isEmpty()) {
      return this;
    }
    if (this.isEmpty()) {
      return base;
    }
    return builder().addAll(base).addAll(this).build();
  }

  public static final class Builder {
    private final ArrayList<long[]> targets = new ArrayList<>();
    private final ArrayList<long[]> inputs = new ArrayList<>();
    private final ArrayList<TagsFormula> formulas = new ArrayList<>();

    private Builder() {}

    /**
     * Adds a single-output formula.
     *
     * @param target the known tag it produces
     * @param formula computes the value, or null for absent
     * @return this builder
     */
    public Builder add(final long target, final TagFormula formula) {
      return add(target, null, formula);
    }

    /**
     * Adds a single-output formula that reads only {@code inputs}, besides the owner's fields, so
     * it can also run detached from the owner ({@link #capturePlan}).
     *
     * @param target the known tag it produces
     * @param inputs every known tag it reads, or null if undeclared
     * @param formula computes the value, or null for absent
     * @return this builder
     */
    public Builder add(final long target, final long[] inputs, final TagFormula formula) {
      if (formula == null) {
        throw new IllegalArgumentException("formula must not be null");
      }
      return add(new long[] {target}, inputs, (in, out) -> out.set(target, formula.compute(in)));
    }

    /**
     * Adds a multiple-output formula. One with exactly the same targets as an existing formula
     * replaces it.
     *
     * @param targets the known tags it produces, all or nothing
     * @param formula computes the outputs
     * @return this builder
     * @throws IllegalArgumentException if a target is not a known tag, is repeated, or overlaps an
     *     existing formula's targets without matching them exactly
     */
    public Builder add(final long[] targets, final TagsFormula formula) {
      return add(targets, null, formula);
    }

    /**
     * Adds a multiple-output formula that reads only {@code inputs}, besides the owner's fields.
     *
     * @param targets the known tags it produces, all or nothing
     * @param inputs every known tag it reads, or null if undeclared
     * @param formula computes the outputs
     * @return this builder
     */
    public Builder add(final long[] targets, final long[] inputs, final TagsFormula formula) {
      if (formula == null || targets == null || targets.length == 0) {
        throw new IllegalArgumentException("a formula needs at least one target");
      }
      long[] sorted = targets.clone();
      Arrays.sort(sorted);
      for (int i = 0; i < sorted.length; ++i) {
        if (!KnownTagCodec.isKnown(sorted[i])) {
          throw new IllegalArgumentException(
              "derived tag targets must be known tags: " + Long.toHexString(sorted[i]));
        }
        if (i > 0 && sorted[i] == sorted[i - 1]) {
          throw new IllegalArgumentException("repeated target: " + Long.toHexString(sorted[i]));
        }
      }
      for (int i = 0; i < this.targets.size(); ++i) {
        long[] existing = this.targets.get(i);
        if (overlaps(existing, sorted)) {
          if (Arrays.equals(existing, sorted)) {
            this.formulas.set(i, formula); // an override
            this.inputs.set(i, inputs == null ? null : inputs.clone());
            return this;
          }
          throw new IllegalArgumentException(
              "formula targets partly overlap another formula's; override all of them or none");
        }
      }
      this.targets.add(sorted);
      this.inputs.add(inputs == null ? null : inputs.clone());
      this.formulas.add(formula);
      return this;
    }

    Builder addAll(TagDerivations table) {
      for (int i = 0; i < table.size(); ++i) {
        add(table.targets(i), table.inputs(i), table.formula(i));
      }
      return this;
    }

    public TagDerivations build() {
      if (formulas.isEmpty()) {
        return EMPTY;
      }
      if (formulas.size() > MAX_FORMULAS) {
        throw new IllegalStateException("more than " + MAX_FORMULAS + " formulas");
      }
      return new TagDerivations(
          targets.toArray(new long[0][]),
          inputs.toArray(new long[0][]),
          formulas.toArray(new TagsFormula[0]));
    }

    private static boolean overlaps(long[] a, long[] b) {
      for (long x : a) {
        for (long y : b) {
          if (x == y) {
            return true;
          }
        }
      }
      return false;
    }
  }
}
