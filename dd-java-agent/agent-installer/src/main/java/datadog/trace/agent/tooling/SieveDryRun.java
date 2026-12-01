package datadog.trace.agent.tooling;

import datadog.trace.agent.tooling.bytebuddy.memoize.Memoizer;
import datadog.trace.agent.tooling.bytebuddy.outline.TypePoolFacade;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import net.bytebuddy.description.type.TypeDescription;

/**
 * Prototype diagnostics, behind {@code -Ddd.prototype.sieve.dryrun=true}: for each type that ends
 * up matching nothing, records whether a constant-pool sieve could have rejected it without an
 * outline or a memo. Changes nothing; prints its tallies at shutdown.
 */
final class SieveDryRun {
  static final boolean ENABLED = Boolean.getBoolean("dd.prototype.sieve.dryrun");

  private static final AtomicLong noMatch = new AtomicLong();
  private static final AtomicLong withBytes = new AtomicLong();
  private static final AtomicLong knownMiss = new AtomicLong();
  private static final AtomicLong noNeedles = new AtomicLong();
  private static final AtomicLong ownNameClear = new AtomicLong();
  private static final AtomicLong supersEmpty = new AtomicLong();
  private static final AtomicLong supersWithBits = new AtomicLong();
  private static final AtomicLong supersUnknown = new AtomicLong();
  private static final AtomicLong supersTrigger = new AtomicLong();
  private static final AtomicLong skippable = new AtomicLong();
  private static final AtomicLong needlesOnly = new AtomicLong();
  private static volatile Memoizer.NeedleReport report;
  private static volatile int reportMatchers = -1;
  private static volatile int alwaysDispatched = -1;

  static {
    if (ENABLED) {
      Runtime.getRuntime().addShutdownHook(new Thread(SieveDryRun::print, "sieve-dry-run"));
    }
  }

  private SieveDryRun() {}

  // supertype state captured before matching, which memoizes the supertypes as a side effect
  private static final ThreadLocal<int[]> beforeState =
      ThreadLocal.withInitial(() -> new int[] {-1});
  private static final ThreadLocal<String> beforeName = new ThreadLocal<>();

  /** Records the direct supertypes' memo state before the type is matched. */
  static void before(TypeDescription target, LazyModules lazyModules) {
    beforeName.set(null);
    byte[] bytes = TypePoolFacade.currentTargetBytecode();
    if (null == bytes || !target.getName().equals(TypePoolFacade.currentTargetName())) {
      return;
    }
    try {
      ClassFile file = new ClassFile(bytes);
      int supers = 0;
      for (String superName : file.supertypes) {
        int state =
            null != lazyModules && lazyModules.isPendingTrigger(superName)
                ? 3
                : Memoizer.superMemoState(superName);
        supers = Math.max(supers, state);
      }
      beforeState.get()[0] = supers;
      beforeName.set(target.getName());
    } catch (Throwable ignored) {
      // leave unknown
    }
  }

  static void alwaysDispatched(int count) {
    alwaysDispatched = count;
  }

  static void record(TypeDescription target, boolean wasKnownMiss, LazyModules lazyModules) {
    noMatch.incrementAndGet();
    if (wasKnownMiss) {
      knownMiss.incrementAndGet();
    }
    byte[] bytes = TypePoolFacade.currentTargetBytecode();
    if (null == bytes || !target.getName().equals(TypePoolFacade.currentTargetName())) {
      return;
    }
    withBytes.incrementAndGet();
    Memoizer.NeedleReport needles = currentReport();
    ClassFile file;
    try {
      file = new ClassFile(bytes);
    } catch (Throwable e) {
      return;
    }
    boolean clearOfNeedles = true;
    for (String utf8 : file.utf8) {
      if (needles.exact.contains(utf8)
          || startsWithAny(utf8, needles.prefixes)
          || endsWithAny(utf8, needles.suffixes)) {
        clearOfNeedles = false;
        break;
      }
    }
    String name = target.getName();
    boolean ownClear =
        !needles.ownExact.contains(name) && !startsWithAny(name, needles.ownPrefixes);
    // 0 empty, 1 with bits, 2 unknown, 3 trigger; as it was before matching
    int supers = name(target).equals(beforeName.get()) ? beforeState.get()[0] : 2;
    if (clearOfNeedles) {
      noNeedles.incrementAndGet();
    }
    if (ownClear) {
      ownNameClear.incrementAndGet();
    }
    switch (supers) {
      case 0:
        supersEmpty.incrementAndGet();
        break;
      case 1:
        supersWithBits.incrementAndGet();
        break;
      case 2:
        supersUnknown.incrementAndGet();
        break;
      default:
        supersTrigger.incrementAndGet();
    }
    if (wasKnownMiss && clearOfNeedles && ownClear) {
      needlesOnly.incrementAndGet();
      if (supers == 0) {
        skippable.incrementAndGet();
      }
    }
  }

  private static String name(TypeDescription target) {
    return target.getName();
  }

  private static Memoizer.NeedleReport currentReport() {
    int count = Memoizer.matcherCount();
    Memoizer.NeedleReport current = report;
    if (null == current || reportMatchers != count) {
      report = current = Memoizer.needleReport();
      reportMatchers = count;
    }
    return current;
  }

  private static boolean startsWithAny(String s, Iterable<String> prefixes) {
    for (String prefix : prefixes) {
      if (s.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  private static boolean endsWithAny(String s, Iterable<String> suffixes) {
    for (String suffix : suffixes) {
      if (s.endsWith(suffix)) {
        return true;
      }
    }
    return false;
  }

  private static void print() {
    Memoizer.NeedleReport needles = currentReport();
    StringBuilder out = new StringBuilder("\n=== sieve dry run ===\n");
    out.append("needles: ")
        .append(needles.exact.size())
        .append(" exact, ")
        .append(needles.prefixes.size())
        .append(" prefixes, ")
        .append(needles.suffixes.size())
        .append(" suffixes; own-name ")
        .append(needles.ownExact.size())
        .append(" exact, ")
        .append(needles.ownPrefixes.size())
        .append(" prefixes\n");
    out.append("matchers: ")
        .append(needles.memberMatchers)
        .append(" member, ")
        .append(needles.annotationMatchers)
        .append(" annotation, ")
        .append(needles.typeMatchers)
        .append(" type; unlowered ")
        .append(needles.unlowered.size())
        .append('\n');
    for (String unlowered : needles.unlowered) {
      out.append("  unlowered ")
          .append(unlowered.length() > 160 ? unlowered.substring(0, 160) : unlowered)
          .append('\n');
    }
    out.append("always-dispatched hierarchy recorders: ").append(alwaysDispatched).append('\n');
    out.append("no-match types ")
        .append(noMatch)
        .append(", with bytes ")
        .append(withBytes)
        .append(", known-type miss ")
        .append(knownMiss)
        .append('\n');
    out.append("  constant pool clear of needles ")
        .append(noNeedles)
        .append(", own name clear ")
        .append(ownNameClear)
        .append('\n');
    out.append("  direct supertypes: empty ")
        .append(supersEmpty)
        .append(", with bits ")
        .append(supersWithBits)
        .append(", unknown ")
        .append(supersUnknown)
        .append(", trigger ")
        .append(supersTrigger)
        .append('\n');
    out.append("  needles+own+known clear ")
        .append(needlesOnly)
        .append(", of which supertypes empty (skippable) ")
        .append(skippable)
        .append('\n');
    System.err.println(out);
  }

  /** Just enough of a class file: its Utf8 entries and its direct supertypes' binary names. */
  private static final class ClassFile {
    final List<String> utf8 = new ArrayList<>();
    final List<String> supertypes = new ArrayList<>();

    ClassFile(byte[] bytes) throws Exception {
      int count = ((bytes[8] & 0xFF) << 8) | (bytes[9] & 0xFF);
      String[] strings = new String[count];
      int[] classNameIndex = new int[count];
      int offset = 10;
      for (int index = 1; index < count; index++) {
        int tag = bytes[offset];
        switch (tag) {
          case 1:
            int length = ((bytes[offset + 1] & 0xFF) << 8) | (bytes[offset + 2] & 0xFF);
            DataInputStream in =
                new DataInputStream(new ByteArrayInputStream(bytes, offset + 1, length + 2));
            strings[index] = in.readUTF();
            utf8.add(strings[index]);
            offset += 3 + length;
            break;
          case 7:
            classNameIndex[index] = ((bytes[offset + 1] & 0xFF) << 8) | (bytes[offset + 2] & 0xFF);
            offset += 3;
            break;
          case 8:
          case 16:
          case 19:
          case 20:
            offset += 3;
            break;
          case 15:
            offset += 4;
            break;
          case 5:
          case 6:
            offset += 9;
            index++;
            break;
          default:
            offset += 5;
        }
      }
      offset += 4; // access flags, this class
      int superIndex = ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
      offset += 2;
      if (superIndex != 0) {
        supertypes.add(strings[classNameIndex[superIndex]].replace('/', '.'));
      }
      int interfaces = ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
      offset += 2;
      for (int i = 0; i < interfaces; i++) {
        int index = ((bytes[offset] & 0xFF) << 8) | (bytes[offset + 1] & 0xFF);
        supertypes.add(strings[classNameIndex[index]].replace('/', '.'));
        offset += 2;
      }
    }
  }
}
