package datadog.trace.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import org.junit.jupiter.api.Test;

class ClassIndexTest {
  /** Defined again by {@link IsolatingLoader}: same name, different class. */
  public static final class Fixture {}

  @Test
  void containsOnlyItsClasses() {
    ClassIndex index = ClassIndex.of(ArrayList.class, HashSet.class, LinkedList.class);

    assertTrue(index.contains(ArrayList.class));
    assertTrue(index.contains(HashSet.class));
    assertTrue(index.contains(LinkedList.class));
    assertFalse(index.contains(HashMap.class));
    assertFalse(index.contains(Object.class));
  }

  @Test
  void aClassWithTheSameNameFromAnotherLoaderIsNotMatched() throws Exception {
    ClassIndex index = ClassIndex.of(Fixture.class);
    Class<?> twin = IsolatingLoader.defineAgain(Fixture.class);

    assertEquals(Fixture.class.getName(), twin.getName());
    assertNotSame(Fixture.class, twin);
    assertTrue(index.contains(Fixture.class));
    assertFalse(index.contains(twin));
  }

  @Test
  void payloadArraysFollowTheSlots() {
    ClassIndex index = ClassIndex.of(ArrayList.class, HashSet.class);
    String[] names = index.mapValues(String.class, Class::getSimpleName);
    int[] lengths = index.mapIntValues(type -> type.getSimpleName().length());

    assertEquals("ArrayList", index.lookup(names, ArrayList.class));
    assertEquals("HashSet", index.lookup(names, HashSet.class));
    assertNull(index.lookup(names, HashMap.class));
    assertEquals(9, index.lookupOrDefault(lengths, ArrayList.class, -1));
    assertEquals(-1, index.lookupOrDefault(lengths, HashMap.class, -1));
  }

  @Test
  void duplicatesAndEmpty() {
    ClassIndex index = ClassIndex.of(ArrayList.class, ArrayList.class);
    assertTrue(index.contains(ArrayList.class));

    ClassIndex empty = ClassIndex.of();
    assertFalse(empty.contains(ArrayList.class));
  }

  /** Defines a class again from its own class file, so the copy has the same name. */
  static final class IsolatingLoader extends ClassLoader {
    IsolatingLoader() {
      super(null);
    }

    static Class<?> defineAgain(Class<?> original) throws IOException {
      return new IsolatingLoader().define(original);
    }

    Class<?> define(Class<?> original) throws IOException {
      String resource = original.getName().replace('.', '/') + ".class";
      try (InputStream in = original.getClassLoader().getResourceAsStream(resource)) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        for (int n; (n = in.read(buffer)) > 0; ) {
          out.write(buffer, 0, n);
        }
        byte[] bytes = out.toByteArray();
        return defineClass(original.getName(), bytes, 0, bytes.length);
      }
    }
  }
}
