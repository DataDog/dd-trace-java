package datadog.trace.agent.tooling.bytebuddy.outline;

import static java.lang.annotation.RetentionPolicy.RUNTIME;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import datadog.instrument.classmatch.ClassFile;
import datadog.trace.agent.tooling.bytebuddy.ClassFileLocators;
import java.io.IOException;
import java.lang.annotation.Retention;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.jar.asm.AnnotationVisitor;
import net.bytebuddy.jar.asm.ClassReader;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.FieldVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class TypeOutlineTest {
  @Retention(RUNTIME)
  @interface Marker {
  }

  @Marker
  @SuppressWarnings("unused")
  static class Sample {
    static final int CONSTANT = 1;
    private String name;
    protected long[] values;

    Sample() {
    }

    Sample(String name) {
      this.name = name;
    }

    @Marker
    public String name() {
      return name;
    }

    int sum(int a, int b) {
      return a + b;
    }

    private static void helper() {}
  }

  static class Empty {
  }

  @BeforeAll
  static void prepareAnnotationOfInterest() {
    AnnotationOutline.prepareAnnotationOutline(Marker.class.getName());
  }

  @Test
  void membersMatchClassFile() throws IOException {
    byte[] bytecode = bytecode(Sample.class);
    TypeOutline outline = new TypeOutline(ClassFile.outline(bytecode));
    Expected expected = Expected.read(bytecode);

    assertEquals(expected.fields, fieldsOf(outline));
    assertEquals(expected.methods, methodsOf(outline));
    assertEquals(expected.classAnnotations, annotationNames(outline.getDeclaredAnnotations()));
  }

  @Test
  void typeWithoutMembersOfInterest() throws IOException {
    byte[] bytecode = bytecode(Empty.class);
    TypeOutline outline = new TypeOutline(ClassFile.outline(bytecode));
    Expected expected = Expected.read(bytecode);

    assertEquals(expected.fields, fieldsOf(outline));
    assertEquals(expected.methods, methodsOf(outline));
    assertEquals(0, outline.getDeclaredAnnotations().size());
  }

  @Test
  void reusesAdaptedListsOnSequentialAccess() throws IOException {
    TypeOutline outline = new TypeOutline(ClassFile.outline(bytecode(Sample.class)));

    assertSame(outline.getDeclaredMethods(), outline.getDeclaredMethods());
    assertSame(outline.getDeclaredFields(), outline.getDeclaredFields());
    assertSame(outline.getDeclaredAnnotations(), outline.getDeclaredAnnotations());
  }

  @Test
  void racingFirstAccessesAgree() throws Exception {
    byte[] bytecode = bytecode(Sample.class);
    Set<String> expected = Expected.read(bytecode).methods;
    int threads = 16;
    ExecutorService pool = Executors.newFixedThreadPool(threads);
    try {
      for (int round = 0; round < 50; round++) {
        TypeOutline outline = new TypeOutline(ClassFile.outline(bytecode));
        CyclicBarrier start = new CyclicBarrier(threads);
        List<Future<Set<String>>> results = new ArrayList<>();
        for (int t = 0; t < threads; t++) {
          results.add(pool.submit(() -> {
            start.await();
            return methodsOf(outline);
          }));
        }
        for (Future<Set<String>> result : results) {
          assertEquals(expected, result.get(10, SECONDS));
        }
        // whichever adaptation won is the one kept from now on
        assertSame(outline.getDeclaredMethods(), outline.getDeclaredMethods());
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static Set<String> fieldsOf(TypeOutline outline) {
    Set<String> fields = new TreeSet<>();
    for (FieldDescription.InDefinedShape f : outline.getDeclaredFields()) {
      fields.add(f.getModifiers() + " " + f.getName() + " " + f.getDescriptor());
    }
    return fields;
  }

  private static Set<String> methodsOf(TypeOutline outline) {
    Set<String> methods = new TreeSet<>();
    for (MethodDescription.InDefinedShape m : outline.getDeclaredMethods()) {
      methods.add(
              m.getModifiers()
          + " "
          + m.getInternalName()
          + m.getDescriptor()
          + " "
          + annotationNames(m.getDeclaredAnnotations())
      );
    }
    return methods;
  }

  private static Set<String> annotationNames(List<? extends AnnotationDescription> annotations) {
    Set<String> names = new TreeSet<>();
    for (AnnotationDescription a : annotations) {
      names.add(a.getAnnotationType().getName());
    }
    return names;
  }

  private static byte[] bytecode(Class<?> type) throws IOException {
    return ClassFileLocators
      .classFileLocator(TypeOutlineTest.class.getClassLoader())
      .locate(type.getName())
      .resolve();
  }

  /**
   * Independent read of the same class file with ASM, limited to the annotation of interest.
   */
  private static final class Expected extends ClassVisitor {
    private static final String MARKER = "L" + Marker.class.getName().replace('.', '/') + ";";
    final Set<String> fields = new TreeSet<>();
    final Set<String> methods = new TreeSet<>();
    final Set<String> classAnnotations = new TreeSet<>();

    private Expected() {
      super(Opcodes.ASM9);
    }

    static Expected read(byte[] bytecode) {
      Expected expected = new Expected();
      new ClassReader(bytecode).accept(expected, ClassReader.SKIP_CODE);
      return expected;
    }

    @Override
    public AnnotationVisitor visitAnnotation(String descriptor, boolean visible) {
      if (MARKER.equals(descriptor)) {
        classAnnotations.add(Marker.class.getName());
      }
      return null;
    }

    @Override
    public FieldVisitor visitField(
        int access,
        String name,
        String descriptor,
        String signature,
        Object value
    ) {
      fields.add(access + " " + name + " " + descriptor);
      return null;
    }

    @Override
    public MethodVisitor visitMethod(
        int access,
        String name,
        String descriptor,
        String signature,
        String[] exceptions
    ) {
      Set<String> annotations = new TreeSet<>();
      return new MethodVisitor(Opcodes.ASM9) {
        @Override
        public AnnotationVisitor visitAnnotation(String annotation, boolean visible) {
          if (MARKER.equals(annotation)) {
            annotations.add(Marker.class.getName());
          }
          return null;
        }

        @Override
        public void visitEnd() {
          methods.add(access + " " + name + descriptor + " " + annotations);
        }
      };
    }
  }
}
