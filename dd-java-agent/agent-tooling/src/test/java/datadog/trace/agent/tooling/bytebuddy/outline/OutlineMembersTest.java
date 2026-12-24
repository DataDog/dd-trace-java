package datadog.trace.agent.tooling.bytebuddy.outline;

import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import datadog.instrument.classmatch.ClassFile;
import datadog.trace.agent.tooling.bytebuddy.ClassFileLocators;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class OutlineMembersTest {

  @Retention(RUNTIME)
  @interface Marker {}

  @SuppressWarnings("unused")
  static class Sample {
    static final int CONSTANT = 1;
    private String name;
    protected long[] values;

    Sample() {}

    @Marker
    public String name() {
      return name;
    }

    int sum(int a, int b) {
      return a + b;
    }

    @Marker
    private static void helper() {}
  }

  @BeforeAll
  static void prepareAnnotationOfInterest() {
    AnnotationOutline.prepareAnnotationOutline(Marker.class.getName());
  }

  @Test
  void flyweightVisitsMatchAdaptedMembers() throws IOException {
    byte[] bytecode = bytecode(Sample.class);
    TypeOutline expected = new TypeOutline(ClassFile.outline(bytecode));
    List<String> expectedFields = describeFields(expected.getDeclaredFields());
    List<String> expectedMethods = describeMethods(expected.getDeclaredMethods());

    TypeOutline pending = new TypeOutline(ClassFile.outline(bytecode));
    assertEquals(expectedFields, visitFields(pending));
    assertEquals(expectedMethods, visitMethods(pending));
  }

  @Test
  void flyweightVisitsThroughCachingType() throws IOException {
    byte[] bytecode = bytecode(Sample.class);
    TypeOutline expected = new TypeOutline(ClassFile.outline(bytecode));

    CachingType cached = new CachingType(new TypeOutline(ClassFile.outline(bytecode)));
    assertEquals(describeFields(expected.getDeclaredFields()), visitFields(cached));
    assertEquals(describeMethods(expected.getDeclaredMethods()), visitMethods(cached));
  }

  /** The memoizer reads class annotations before visiting members; that must not adapt them. */
  @Test
  void readingClassAnnotationsLeavesMembersForFlyweights() throws IOException {
    TypeOutline outline = new TypeOutline(ClassFile.outline(bytecode(Sample.class)));
    outline.getDeclaredAnnotations();

    List<Object> fields = new ArrayList<>();
    OutlineMembers.visitFields(
        outline, new BitSet(), new BitSet(), (ids, f, memo) -> fields.add(f));
    List<Object> methods = new ArrayList<>();
    OutlineMembers.visitMethods(
        outline, new BitSet(), new BitSet(), (ids, m, memo) -> methods.add(m));

    assertTrue(fields.size() > 1 && methods.size() > 1, "Sample needs several of each");
    for (Object field : fields) {
      assertSame(fields.get(0), field, "fields should be visited with one flyweight");
    }
    for (Object method : methods) {
      assertSame(methods.get(0), method, "methods should be visited with one flyweight");
    }
  }

  @Test
  void adaptedMembersAreVisitedFromTheirLists() throws IOException {
    TypeOutline outline = new TypeOutline(ClassFile.outline(bytecode(Sample.class)));
    List<String> adapted = describeMethods(outline.getDeclaredMethods());

    List<Object> visited = new ArrayList<>();
    OutlineMembers.visitMethods(
        outline, new BitSet(), new BitSet(), (ids, m, memo) -> visited.add(m));

    assertEquals(adapted.size(), visited.size());
    for (int i = 0; i < visited.size(); i++) {
      assertSame(outline.getDeclaredMethods().get(i), visited.get(i));
    }
  }

  @Test
  void adaptedMethodAnnotationsAreSafeToShare() throws Exception {
    byte[] bytecode = bytecode(Sample.class);
    for (int round = 0; round < 50; round++) {
      TypeOutline outline = new TypeOutline(ClassFile.outline(bytecode));
      MethodDescription.InDefinedShape name = null;
      for (MethodDescription.InDefinedShape m : outline.getDeclaredMethods()) {
        if (m.getName().equals("name")) {
          name = m;
        }
      }
      MethodDescription.InDefinedShape shared = name;
      int threads = 16;
      CountDownLatch start = new CountDownLatch(1);
      ExecutorService pool = Executors.newFixedThreadPool(threads);
      try {
        List<Future<Integer>> sizes = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
          sizes.add(
              pool.submit(() -> {
                start.await();
                return shared.getDeclaredAnnotations().size();
              }));
        }
        start.countDown();
        for (Future<Integer> size : sizes) {
          assertEquals(1, size.get(), "round " + round);
        }
      } finally {
        pool.shutdownNow();
      }
      assertSame(shared.getDeclaredAnnotations(), shared.getDeclaredAnnotations());
    }
  }

  @Test
  void contextIsPassedThrough() throws IOException {
    TypeOutline outline = new TypeOutline(ClassFile.outline(bytecode(Sample.class)));
    BitSet ids = new BitSet();
    BitSet memo = new BitSet();
    OutlineMembers.visitFields(
        outline,
        ids,
        memo,
        (i, f, m) -> {
          assertSame(ids, i);
          assertSame(memo, m);
        });
  }

  /** A re-pointed flyweight hashes as the member it now stands for, as equal members must. */
  @Test
  void flyweightHashesMatchAdaptedMembers() throws IOException {
    byte[] bytecode = bytecode(Sample.class);
    TypeOutline expected = new TypeOutline(ClassFile.outline(bytecode));
    List<Integer> expectedFields = new ArrayList<>();
    for (FieldDescription field : expected.getDeclaredFields()) {
      expectedFields.add(field.hashCode());
    }
    List<Integer> expectedMethods = new ArrayList<>();
    for (MethodDescription method : expected.getDeclaredMethods()) {
      expectedMethods.add(method.hashCode());
    }

    TypeOutline pending = new TypeOutline(ClassFile.outline(bytecode));
    List<Integer> fields = new ArrayList<>();
    List<Integer> methods = new ArrayList<>();
    OutlineMembers.visitFields(
        pending, new BitSet(), new BitSet(), (ids, f, memo) -> fields.add(f.hashCode()));
    OutlineMembers.visitMethods(
        pending, new BitSet(), new BitSet(), (ids, m, memo) -> methods.add(m.hashCode()));

    assertEquals(expectedFields, fields);
    assertEquals(expectedMethods, methods);
  }

  private static List<String> visitFields(TypeDescription type) {
    List<String> seen = new ArrayList<>();
    OutlineMembers.visitFields(
        type,
        new BitSet(),
        new BitSet(),
        (ids, f, memo) -> seen.add(describe((FieldDescription.InDefinedShape) f)));
    return seen;
  }

  private static List<String> visitMethods(TypeDescription type) {
    List<String> seen = new ArrayList<>();
    OutlineMembers.visitMethods(
        type,
        new BitSet(),
        new BitSet(),
        (ids, m, memo) -> seen.add(describe((MethodDescription.InDefinedShape) m)));
    return seen;
  }

  private static List<String> describeFields(List<FieldDescription.InDefinedShape> fields) {
    List<String> out = new ArrayList<>();
    for (FieldDescription.InDefinedShape f : fields) {
      out.add(describe(f));
    }
    return out;
  }

  private static List<String> describeMethods(List<MethodDescription.InDefinedShape> methods) {
    List<String> out = new ArrayList<>();
    for (MethodDescription.InDefinedShape m : methods) {
      out.add(describe(m));
    }
    return out;
  }

  private static String describe(FieldDescription.InDefinedShape f) {
    return f.getModifiers()
        + " "
        + f.getActualName()
        + " "
        + f.getDescriptor()
        + " "
        + annotations(f.getDeclaredAnnotations())
        + " "
        + f.getDeclaringType().getTypeName();
  }

  private static String describe(MethodDescription.InDefinedShape m) {
    return m.getModifiers()
        + " "
        + m.getInternalName()
        + m.getDescriptor()
        + " "
        + annotations(m.getDeclaredAnnotations())
        + " params="
        + m.getParameters().size()
        + " "
        + m.getDeclaringType().getTypeName();
  }

  private static List<String> annotations(List<? extends AnnotationDescription> annotations) {
    List<String> names = new ArrayList<>();
    for (AnnotationDescription a : annotations) {
      names.add(a.getAnnotationType().getName());
    }
    return names;
  }

  private static byte[] bytecode(Class<?> type) throws IOException {
    return ClassFileLocators.classFileLocator(OutlineMembersTest.class.getClassLoader())
        .locate(type.getName())
        .resolve();
  }
}
