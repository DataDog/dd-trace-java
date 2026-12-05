package datadog.trace.agent.tooling.bytebuddy;

import datadog.trace.agent.tooling.context.asm.SerialVersionUIDInjector;
import datadog.trace.agent.tooling.muzzle.Reference;
import datadog.trace.api.InstrumenterConfig;
import datadog.trace.bootstrap.instrumentation.api.Field;
import java.io.Serializable;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import net.bytebuddy.asm.AsmVisitorWrapper;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDefinition;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.implementation.Implementation;
import net.bytebuddy.jar.asm.ClassVisitor;
import net.bytebuddy.jar.asm.FieldVisitor;
import net.bytebuddy.jar.asm.MethodVisitor;
import net.bytebuddy.jar.asm.Opcodes;
import net.bytebuddy.jar.asm.Type;
import net.bytebuddy.pool.TypePool;
import net.bytebuddy.utility.OpenedClassReader;

/**
 * Makes the instrumented class implement an accessor interface whose methods each return one of its
 * fields, so agent code can read private fields without reflection: each getter is a plain field
 * read. Install it as type advice with {@code TypeTransformer#installFieldAccessors(Class)}, from
 * an instrumentation that is {@code Instrumenter.WithStructuralChange} with the accessor interface
 * as its marker.
 *
 * <p>All or nothing: the interface and getters are added only if every named field is declared by
 * the class, is non-static and has exactly its getter's return type. Otherwise the class is left as
 * it is, and agent code sees an instance that doesn't implement the interface. Callers therefore
 * check {@code instanceof} and keep a path for classes without the accessor: classes loaded before
 * the agent, types matched by hierarchy, or a known type in a {@code ForKnownTypes} list that lacks
 * the fields.
 *
 * <p>Muzzle: for a {@code ForSingleType} or {@code ForKnownTypes} instrumentation, the muzzle
 * generator turns the fields into references of the <em>whole module</em>, so a library version
 * without them disables all of the module's instrumentation. Install accessors from a module of
 * their own.
 *
 * <p>The accessor interface can be a class of the instrumentation module: installing the accessors
 * also injects it, as a helper, into the instrumented class's loader, ahead of the class itself. An
 * interface on the bootstrap class path is used as it is. Agent code that reads the accessors must
 * see the same interface, so its helpers must be injected into the same loader (and declare the
 * interface as a helper, or use {@code injectHelperDependencies()}). Each of the interface's
 * abstract methods is a getter taking no arguments: {@code $$DD$$__foo()} returns field {@code
 * foo}, and a {@link Field} annotation names a field the getter's name doesn't. The {@code
 * $$DD$$__} prefix also keeps getters from colliding with the class's own methods; a class that
 * declares or inherits a method taking no arguments with a getter's name is left alone. A getter
 * may be redeclared with a narrower return type, or inherited from several superinterfaces with
 * different ones: every return type is implemented, and the field's type is the narrowest.
 *
 * <p>Adding an interface and methods changes a {@code Serializable} class's default {@code
 * serialVersionUID}, so a class that declares none gets its original value pinned as a field, as
 * the field-backed context stores do (unless {@code serialVersionUID} field injection is disabled).
 *
 * <p>This class lives in agent-tooling and is public so it loads alongside agent-tooling, not in
 * the instrumentation module's own class loader: a package-private visitor nested in an
 * instrumentation can't be reached from the module across those loaders.
 */
public final class FieldAccessors implements AsmVisitorWrapper {
  private final String accessorInterface;
  // the fields read, each once and sorted, with its type: the most specific getter return type
  private final String[] fields;
  private final String[] fieldDescriptors;
  // the getters generated: one per name and return type the interface leaves abstract
  private final String[] getters;
  private final String[] getterDescriptors;
  private final int[] getterFields;

  /** The getter-name prefix that names a getter's field by convention. */
  public static final String GETTER_PREFIX = "$$DD$$__";

  /**
   * @param accessorInterface the interface to add: each abstract method is a getter taking no
   *     arguments, returning the field named by its {@link Field} annotation or, without one, by
   *     its name after the {@link #GETTER_PREFIX}
   */
  public FieldAccessors(Class<?> accessorInterface) {
    if (!accessorInterface.isInterface()) {
      throw new IllegalArgumentException(accessorInterface + " is not an interface");
    }
    this.accessorInterface = Type.getInternalName(accessorInterface);
    List<Method> generated = abstractGetters(accessorInterface);
    if (generated.isEmpty()) {
      throw new IllegalArgumentException(accessorInterface + " declares no getters");
    }
    // each field's type is the getter return type that every other getter of it accepts
    Map<String, Class<?>> fieldTypes = new TreeMap<>(); // sorted, for a stable order
    for (Method getter : generated) {
      String field = fieldName(getter);
      Class<?> known = fieldTypes.get(field);
      Class<?> type = getter.getReturnType();
      if (known == null || known.isAssignableFrom(type)) {
        fieldTypes.put(field, type);
      } else if (!type.isAssignableFrom(known)) {
        throw new IllegalArgumentException(
            "getters of field " + field + " return unrelated types " + known + " and " + type);
      }
    }
    this.fields = fieldTypes.keySet().toArray(new String[0]);
    this.fieldDescriptors = new String[fields.length];
    for (int i = 0; i < fields.length; i++) {
      fieldDescriptors[i] = Type.getDescriptor(fieldTypes.get(fields[i]));
    }
    int count = generated.size();
    this.getters = new String[count];
    this.getterDescriptors = new String[count];
    this.getterFields = new int[count];
    for (int i = 0; i < count; i++) {
      Method getter = generated.get(i);
      getters[i] = getter.getName();
      getterDescriptors[i] = Type.getMethodDescriptor(getter);
      getterFields[i] = Arrays.binarySearch(fields, fieldName(getter));
    }
  }

  /**
   * Every getter the class must implement: one per name and descriptor that the interface or a
   * superinterface declares abstract, unless a default method of a subinterface covers it, as
   * javac's bridge for a covariant redeclaration does. {@code Class.getMethods()} isn't enough: it
   * keeps only the most specific of the declarations inherited from unrelated superinterfaces, and
   * the JVM still needs the others implemented.
   */
  private static List<Method> abstractGetters(Class<?> accessorInterface) {
    Map<String, List<Method>> abstracts = new TreeMap<>(); // sorted, for a stable order
    Map<String, List<Method>> defaults = new HashMap<>();
    for (Class<?> type : withSuperinterfaces(accessorInterface)) {
      for (Method method : type.getDeclaredMethods()) {
        boolean isAbstract = Modifier.isAbstract(method.getModifiers());
        if (!isAbstract && !method.isDefault()) {
          continue; // static or private
        }
        if (method.getParameterCount() != 0) {
          if (isAbstract) {
            // only no-argument getters are generated, so this would be left unimplemented and
            // throw AbstractMethodError when called
            throw new IllegalArgumentException(method + " takes arguments");
          }
          continue;
        }
        if (isAbstract && method.getReturnType() == void.class) {
          throw new IllegalArgumentException(method + " returns nothing");
        }
        String key = method.getName() + Type.getMethodDescriptor(method);
        (isAbstract ? abstracts : defaults)
            .computeIfAbsent(key, unused -> new ArrayList<>())
            .add(method);
      }
    }
    List<Method> getters = new ArrayList<>();
    for (Map.Entry<String, List<Method>> entry : abstracts.entrySet()) {
      List<Method> declarations = entry.getValue();
      List<Method> candidates = defaults.get(entry.getKey());
      if (candidates == null) {
        getters.add(declarations.get(0));
      } else if (!anyCovers(candidates, declarations)) {
        // which declaration the JVM picks isn't something a generated getter should decide
        throw new IllegalArgumentException(
            declarations.get(0) + " is abstract in one interface and default in another");
      }
    }
    return getters;
  }

  /** The interface and all its superinterfaces, each once. */
  private static Set<Class<?>> withSuperinterfaces(Class<?> type) {
    Set<Class<?>> all = new LinkedHashSet<>(); // in a stable order, for stable error messages
    Deque<Class<?>> pending = new ArrayDeque<>();
    pending.add(type);
    while (!pending.isEmpty()) {
      Class<?> next = pending.poll();
      if (all.add(next)) {
        pending.addAll(Arrays.asList(next.getInterfaces()));
      }
    }
    return all;
  }

  /**
   * Whether a default method overrides every abstract declaration: its interface extends theirs.
   */
  private static boolean anyCovers(List<Method> defaults, List<Method> declarations) {
    for (Method candidate : defaults) {
      boolean coversAll = true;
      for (Method declaration : declarations) {
        if (!declaration.getDeclaringClass().isAssignableFrom(candidate.getDeclaringClass())) {
          coversAll = false;
          break;
        }
      }
      if (coversAll) {
        return true;
      }
    }
    return false;
  }

  private static String fieldName(Method getter) {
    Field field = getter.getAnnotation(Field.class);
    if (field != null) {
      return field.value();
    }
    String name = getter.getName();
    if (name.startsWith(GETTER_PREFIX) && name.length() > GETTER_PREFIX.length()) {
      return name.substring(GETTER_PREFIX.length());
    }
    throw new IllegalArgumentException(
        getter + " needs @Field, or a name of " + GETTER_PREFIX + " and the field");
  }

  /** The accessor interface's binary name. */
  public String accessorInterfaceName() {
    return accessorInterface.replace('/', '.');
  }

  /**
   * A muzzle reference requiring {@code className} to have every named field, non-static, with its
   * getters' most specific return type. The muzzle generator adds it for each {@code
   * installFieldAccessors} call, so muzzle checks the fields against every library version in the
   * instrumentation's range, and skips the instrumentation where they're missing. Muzzle also
   * accepts a field the class inherits, which {@link #appliesTo} doesn't: a version that moved a
   * field to a superclass passes muzzle, and the class is then left without the accessor.
   */
  public Reference muzzleReference(String className) {
    Reference.Builder builder = new Reference.Builder(className);
    for (int i = 0; i < fields.length; i++) {
      builder.withField(
          new String[0], Reference.EXPECTS_NON_STATIC, fields[i], fieldDescriptors[i]);
    }
    return builder.build();
  }

  /**
   * Whether the accessors would be installed on {@code type}: it declares every named field,
   * non-static, with its getters' most specific return type, and neither declares nor inherits a
   * method taking no arguments with a getter's name.
   */
  public boolean appliesTo(TypeDescription type) {
    return hasFields(type.getDeclaredFields()) && !hasGetterNames(type);
  }

  private boolean hasFields(FieldList<FieldDescription.InDefinedShape> declared) {
    for (int i = 0; i < fields.length; i++) {
      boolean found = false;
      for (FieldDescription.InDefinedShape field : declared) {
        if (field.getName().equals(fields[i])) {
          found = !field.isStatic() && field.getDescriptor().equals(fieldDescriptors[i]);
          break;
        }
      }
      if (!found) {
        return false;
      }
    }
    return true;
  }

  /**
   * Whether {@code type}, a superclass or any of their interfaces declares a method taking no
   * arguments with a getter's name, whatever it returns. A generated getter would then be a
   * duplicate method (rejected by the JVM), override an inherited method, or be found by reflection
   * in its place; so the class is left alone, which includes a class that already implements the
   * accessor interface. A type that can't be resolved counts as a match, to be safe.
   */
  private boolean hasGetterNames(TypeDescription type) {
    try {
      Set<String> visited = new HashSet<>();
      Deque<TypeDefinition> pending = new ArrayDeque<>();
      pending.add(type);
      while (!pending.isEmpty()) {
        TypeDescription next = pending.poll().asErasure();
        if (!visited.add(next.getName())) {
          continue;
        }
        for (MethodDescription.InDefinedShape method : next.getDeclaredMethods()) {
          if (method.getParameters().isEmpty() && isGetterName(method.getInternalName())) {
            return true;
          }
        }
        TypeDefinition superClass = next.getSuperClass();
        if (superClass != null) {
          pending.add(superClass);
        }
        pending.addAll(next.getInterfaces());
      }
      return false;
    } catch (RuntimeException unresolved) {
      return true;
    }
  }

  private boolean isGetterName(String name) {
    for (String getter : getters) {
      if (getter.equals(name)) {
        return true;
      }
    }
    return false;
  }

  @Override
  public int mergeWriter(int flags) {
    return flags;
  }

  @Override
  public int mergeReader(int flags) {
    return flags;
  }

  @Override
  public ClassVisitor wrap(
      TypeDescription instrumentedType,
      ClassVisitor classVisitor,
      Implementation.Context implementationContext,
      TypePool typePool,
      FieldList<FieldDescription.InDefinedShape> fields,
      MethodList<?> methods,
      int writerFlags,
      int readerFlags) {
    return appliesTo(instrumentedType)
        ? new AddAccessors(classVisitor, instrumentedType)
        : classVisitor;
  }

  private final class AddAccessors extends ClassVisitor {
    private final TypeDescription instrumentedType;
    private final String className;
    // fed the class's original structure, to pin its default serialVersionUID (null if not needed)
    private SerialVersionUIDInjector serialVersionUIDInjector;

    AddAccessors(ClassVisitor classVisitor, TypeDescription instrumentedType) {
      super(OpenedClassReader.ASM_API, classVisitor);
      this.instrumentedType = instrumentedType;
      this.className = instrumentedType.getInternalName();
    }

    @Override
    public void visit(
        int version,
        int access,
        String name,
        String signature,
        String superName,
        String[] interfaces) {
      if (interfaces == null) {
        interfaces = new String[0]; // ASM passes null for a class with no interfaces
      }
      if (InstrumenterConfig.get().isSerialVersionUIDFieldInjection()
          && instrumentedType.isAssignableTo(Serializable.class)) {
        serialVersionUIDInjector = new SerialVersionUIDInjector();
        serialVersionUIDInjector.visit(version, access, name, signature, superName, interfaces);
      }
      String[] withAccessor = new String[interfaces.length + 1];
      System.arraycopy(interfaces, 0, withAccessor, 0, interfaces.length);
      withAccessor[interfaces.length] = accessorInterface;
      if (signature != null) {
        signature += 'L' + accessorInterface + ';';
      }
      super.visit(version, access, name, signature, superName, withAccessor);
    }

    @Override
    public FieldVisitor visitField(
        int access, String name, String descriptor, String signature, Object value) {
      if (serialVersionUIDInjector != null) {
        serialVersionUIDInjector.visitField(access, name, descriptor, signature, value);
      }
      return super.visitField(access, name, descriptor, signature, value);
    }

    @Override
    public MethodVisitor visitMethod(
        int access, String name, String descriptor, String signature, String[] exceptions) {
      if (serialVersionUIDInjector != null) {
        serialVersionUIDInjector.visitMethod(access, name, descriptor, signature, exceptions);
      }
      return super.visitMethod(access, name, descriptor, signature, exceptions);
    }

    @Override
    public void visitInnerClass(String name, String outerName, String innerName, int access) {
      if (serialVersionUIDInjector != null) {
        serialVersionUIDInjector.visitInnerClass(name, outerName, innerName, access);
      }
      super.visitInnerClass(name, outerName, innerName, access);
    }

    @Override
    public void visitEnd() {
      for (int i = 0; i < getters.length; i++) {
        // synthetic, so tooling that filters synthetic members passes over them
        MethodVisitor mv =
            cv.visitMethod(
                Opcodes.ACC_PUBLIC | Opcodes.ACC_SYNTHETIC,
                getters[i],
                getterDescriptors[i],
                null,
                null);
        // a getter whose return type is wider than the field's returns the field as it is
        String fieldDescriptor = fieldDescriptors[getterFields[i]];
        mv.visitCode();
        mv.visitVarInsn(Opcodes.ALOAD, 0);
        mv.visitFieldInsn(Opcodes.GETFIELD, className, fields[getterFields[i]], fieldDescriptor);
        mv.visitInsn(Type.getReturnType(getterDescriptors[i]).getOpcode(Opcodes.IRETURN));
        mv.visitMaxs(Type.getType(fieldDescriptor).getSize(), 1);
        mv.visitEnd();
      }
      if (serialVersionUIDInjector != null) {
        serialVersionUIDInjector.injectSerialVersionUID(instrumentedType, cv);
        serialVersionUIDInjector = null;
      }
      super.visitEnd();
    }
  }
}
