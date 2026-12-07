package datadog.footprint;

import java.lang.instrument.Instrumentation;
import java.lang.ref.Reference;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.zip.ZipFile;
import org.openjdk.jol.vm.VM;
import sun.misc.Unsafe;

/** Bounded, identity-based object accounting. This does not compute GC retained size. */
final class HeapGraph {
  private static final Unsafe UNSAFE = unsafe();
  private static Method uncachedFields;
  private static final int MAX_OBJECTS = 250_000;

  record Root(String component, Object value) {}

  record Result(
      long bytes,
      long objects,
      long additionalAgentMetadataBytes,
      Map<String, Long> components,
      Map<String, Long> classes,
      Map<String, Long> classCounts,
      Map<String, Long> largeByteArraysByOwner,
      Map<String, Long> boundaries,
      Map<String, Long> unreadableFields) {}

  private static final class Node {
    final long bytes;
    final Set<String> owners = new TreeSet<>();

    Node(long bytes) {
      this.bytes = bytes;
    }
  }

  static void initialise(Instrumentation instrumentation) throws Exception {
    // Supply the launch-time Instrumentation instance so JOL never needs dynamic attach.
    Class<?> support = Class.forName("org.openjdk.jol.vm.InstrumentationSupport");
    var premain = support.getDeclaredMethod("premain", String.class, Instrumentation.class);
    premain.setAccessible(true);
    premain.invoke(null, null, instrumentation);
    VM.current().details();
    uncachedFields = Class.class.getDeclaredMethod("getDeclaredFields0", boolean.class);
    uncachedFields.setAccessible(true);
  }

  static Field[] declaredFields(Class<?> type) {
    return uncachedFields != null && agentType(type) ? rawFields(type) : type.getDeclaredFields();
  }

  private static Field[] rawFields(Class<?> type) {
    try {
      // Class.getDeclaredFields caches Field roots for the classes inspected by this probe.
      return (Field[]) uncachedFields.invoke(type, false);
    } catch (ReflectiveOperationException error) {
      throw new IllegalStateException("Cannot enumerate fields in " + type.getName(), error);
    }
  }

  static boolean agentType(Class<?> type) {
    String name = type.getName();
    if (name.startsWith("datadog.footprint.")) {
      return false;
    }
    ClassLoader loader = type.getClassLoader();
    return name.startsWith("datadog.")
        || name.startsWith("com.datadog.")
        || (loader != null && loader.getClass().getName().startsWith("datadog.trace.bootstrap."));
  }

  static String component(Class<?> type) {
    String name = type.getName();
    if (name.startsWith("com.datadog.iast.") || name.contains(".iast.")) {
      return "iast";
    }
    if (name.startsWith("datadog.trace.instrumentation.")) {
      return "instrumentation";
    }
    if (name.startsWith("datadog.trace.core.")
        || name.startsWith("datadog.trace.common.")
        || name.startsWith("datadog.trace.agent.core.")
        || name.startsWith("datadog.trace.agent.common.")) {
      return "tracing";
    }
    if (name.startsWith("datadog.trace.agent.")
        || name.startsWith("datadog.trace.bootstrap.")
        || name.startsWith("net.bytebuddy.")) {
      return "bootstrap-tooling";
    }
    return "shared-infrastructure";
  }

  static List<Root> staticRoots(Class<?>[] loaded) {
    List<Root> roots = new ArrayList<>();
    for (Class<?> type : loaded) {
      // Reading an uninitialised class's static fields must not start another agent subsystem.
      if (!agentType(type) || type.isArray() || UNSAFE.shouldBeInitialized(type)) {
        continue;
      }
      roots.add(new Root(component(type), type));
      for (Field field : declaredFields(type)) {
        if (Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
          Object value =
              UNSAFE.getObject(UNSAFE.staticFieldBase(field), UNSAFE.staticFieldOffset(field));
          if (value != null) {
            roots.add(new Root(component(type), value));
          }
        }
      }
    }
    return roots;
  }

  static Set<Object> agentMetadataRoots(Class<?>[] loaded, List<Root> roots) throws Exception {
    Set<Object> agentArchives = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    if (uncachedFields == null) return agentArchives;
    Field reflectionData = field(Class.class, "reflectionData");
    Field referent = field(Reference.class, "referent");
    Set<ClassLoader> loaders = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
    for (Class<?> type : loaded) {
      if (!agentType(type) || type.isArray()) continue;
      if (UNSAFE.shouldBeInitialized(type)) roots.add(new Root("agent-metadata", type));
      Object cache = read(type, reflectionData);
      if (cache != null) {
        roots.add(new Root("agent-metadata", cache));
        Object existing = read(cache, referent);
        if (existing != null) roots.add(new Root("agent-metadata", existing));
      }
      ClassLoader loader = type.getClassLoader();
      if (loader != null && agentType(loader.getClass()) && loaders.add(loader)) {
        roots.add(new Root("agent-metadata", loader));
        for (Field field : declaredFields(loader.getClass())) {
          if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
            Object value = read(loader, field);
            if (value != null) roots.add(new Root("agent-metadata", value));
            if (field.getName().equals("agentJarFile") && value instanceof ZipFile) {
              Object resource = read(value, field(ZipFile.class, "res"));
              agentArchives.add(read(resource, field(resource.getClass(), "zsrc")));
            }
          }
        }
      }
    }
    return agentArchives;
  }

  private static Field field(Class<?> type, String name) throws NoSuchFieldException {
    for (Field field : rawFields(type)) if (field.getName().equals(name)) return field;
    throw new NoSuchFieldException(type.getName() + "." + name);
  }

  static void threadRoots(List<Root> roots) throws Exception {
    for (Thread thread : Thread.getAllStackTraces().keySet()) {
      for (String name : List.of("threadLocals", "inheritableThreadLocals")) {
        Field field = Thread.class.getDeclaredField(name);
        Object locals = read(thread, field);
        if (locals == null) {
          continue;
        }
        Field table = locals.getClass().getDeclaredField("table");
        for (Object entry : (Object[]) read(locals, table)) {
          if (entry != null) {
            Object value = read(entry, entry.getClass().getDeclaredField("value"));
            if (value != null && agentType(value.getClass())) {
              roots.add(new Root(component(value.getClass()), value));
            }
          }
        }
      }
    }
  }

  static Result measure(List<Root> roots) {
    return measure(roots, Set.of(), null);
  }

  static Result measure(List<Root> roots, Set<Object> agentArchives, Consumer<Set<Object>> mark) {
    IdentityHashMap<Object, Node> nodes = new IdentityHashMap<>();
    Map<String, List<Object>> groups = new TreeMap<>();
    Map<String, Long> boundaries = new TreeMap<>();
    Map<String, Long> unreadable = new TreeMap<>();
    Map<byte[], String> arrayOwners = new IdentityHashMap<>();
    Map<Class<?>, List<Field>> fields = new IdentityHashMap<>();
    for (Root root : roots) {
      if (root.value != null) {
        groups.computeIfAbsent(root.component, ignored -> new ArrayList<>()).add(root.value);
      }
    }
    for (var group : groups.entrySet()) {
      var visited = new IdentityHashMap<Object, Boolean>();
      var pending = new ArrayDeque<>(group.getValue());
      while (!pending.isEmpty()) {
        Object value = pending.removeLast();
        if (visited.put(value, Boolean.TRUE) != null) {
          continue;
        }
        Class<?> type = value.getClass();
        if (!allowed(type)
            || (type.getName().equals("java.util.zip.ZipFile$Source")
                && !agentArchives.contains(value))) {
          boundaries.merge(type.getName(), 1L, Long::sum);
          continue;
        }
        Node node = nodes.computeIfAbsent(value, object -> new Node(VM.current().sizeOf(object)));
        node.owners.add(group.getKey());
        if (nodes.size() > MAX_OBJECTS) {
          throw new IllegalStateException("Object graph exceeds " + MAX_OBJECTS + " objects");
        }
        if (value instanceof Class<?>
            || value instanceof ClassLoader
            || value instanceof Thread
            || value instanceof ThreadGroup) {
          boundaries.merge(type.getName(), 1L, Long::sum);
        } else if (type.isArray()) {
          if (!type.getComponentType().isPrimitive()) {
            for (int i = 0; i < Array.getLength(value); i++) {
              Object element = Array.get(value, i);
              if (element != null) {
                pending.add(element);
              }
            }
          }
        } else {
          for (Field field : fields.computeIfAbsent(type, HeapGraph::referenceFields)) {
            if (field.getDeclaringClass() == Reference.class
                && field.getName().equals("referent")) {
              boundaries.merge("java.lang.ref.Reference.referent", 1L, Long::sum);
              continue;
            }
            try {
              Object child = read(value, field);
              if (child != null) {
                if (child instanceof byte[] array && array.length >= 1024) {
                  arrayOwners.putIfAbsent(
                      array, field.getDeclaringClass().getName() + "." + field.getName());
                }
                pending.add(child);
              }
            } catch (ReflectiveOperationException | RuntimeException e) {
              unreadable.merge(field.toString(), 1L, Long::sum);
            }
          }
        }
      }
    }
    long bytes = 0;
    long metadataBytes = 0;
    Map<String, Long> components = new TreeMap<>();
    Map<String, Long> classes = new TreeMap<>();
    Map<String, Long> classCounts = new TreeMap<>();
    Map<String, Long> largeByteArraysByOwner = new TreeMap<>();
    for (var entry : nodes.entrySet()) {
      Node node = entry.getValue();
      bytes += node.bytes;
      String owner = node.owners.size() == 1 ? node.owners.iterator().next() : "shared";
      if (owner.equals("agent-metadata")) metadataBytes += node.bytes;
      components.merge(owner, node.bytes, Long::sum);
      classes.merge(entry.getKey().getClass().getName(), node.bytes, Long::sum);
      classCounts.merge(entry.getKey().getClass().getName(), 1L, Long::sum);
      String arrayOwner = arrayOwners.get(entry.getKey());
      if (arrayOwner != null) {
        largeByteArraysByOwner.merge(arrayOwner, node.bytes, Long::sum);
      }
    }
    if (mark != null) {
      mark.accept(nodes.keySet());
    }
    return new Result(
        bytes,
        nodes.size(),
        metadataBytes,
        components,
        classes,
        classCounts,
        largeByteArraysByOwner,
        boundaries,
        unreadable);
  }

  static boolean allowed(Class<?> type) {
    if (type.isArray()) {
      return true;
    }
    String name = type.getName();
    return agentType(type)
        || name.startsWith("java.")
        || name.startsWith("javax.management.")
        || name.startsWith("jdk.")
        || name.startsWith("sun.");
  }

  private static List<Field> referenceFields(Class<?> type) {
    List<Field> fields = new ArrayList<>();
    for (Class<?> current = type; current != null; current = current.getSuperclass()) {
      for (Field field : declaredFields(current)) {
        if (!Modifier.isStatic(field.getModifiers()) && !field.getType().isPrimitive()) {
          fields.add(field);
        }
      }
    }
    return fields;
  }

  static Object read(Object owner, Field field) throws IllegalAccessException {
    if (field.trySetAccessible()) {
      return field.get(owner);
    }
    return UNSAFE.getObject(owner, UNSAFE.objectFieldOffset(field));
  }

  private static Unsafe unsafe() {
    try {
      Field field = Unsafe.class.getDeclaredField("theUnsafe");
      field.setAccessible(true);
      return (Unsafe) field.get(null);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }
}
