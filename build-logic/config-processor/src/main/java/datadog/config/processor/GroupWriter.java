package datadog.config.processor;

import static datadog.config.processor.Names.ARRAYS;
import static datadog.config.processor.Names.CLASS;
import static datadog.config.processor.Names.COLLECTIONS;
import static datadog.config.processor.Names.CONFIG;
import static datadog.config.processor.Names.CONFIG_INTERNALS;
import static datadog.config.processor.Names.FAMILY_SPEC;
import static datadog.config.processor.Names.GENERATED;
import static datadog.config.processor.Names.GROUP_DESCRIPTOR;
import static datadog.config.processor.Names.KEY_SPEC;
import static datadog.config.processor.Names.LIFECYCLE;
import static datadog.config.processor.Names.LIST;
import static datadog.config.processor.Names.NULL_POINTER_EXCEPTION;
import static datadog.config.processor.Names.RESOLUTION;
import static datadog.config.processor.Names.STRING;
import static datadog.config.processor.Names.constant;
import static datadog.config.processor.Names.quote;
import static datadog.config.processor.SourceBuilder.Expr.call;
import static datadog.config.processor.SourceBuilder.Expr.chain;
import static datadog.config.processor.SourceBuilder.Expr.conditional;
import static datadog.config.processor.SourceBuilder.Expr.text;
import static java.util.Arrays.asList;
import static javax.lang.model.element.ElementKind.METHOD;
import static javax.lang.model.element.Modifier.PRIVATE;
import static javax.lang.model.element.Modifier.PROTECTED;
import static javax.lang.model.element.Modifier.PUBLIC;

import datadog.config.processor.Declarations.Declaration;
import datadog.config.processor.Group.Binding;
import datadog.config.processor.Group.DerivedValue;
import datadog.config.processor.Group.Family;
import datadog.config.processor.Group.Key;
import datadog.config.processor.SourceBuilder.Expr;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import javax.lang.model.element.Element;
import javax.lang.model.element.ElementKind;
import javax.lang.model.element.ExecutableElement;
import javax.lang.model.element.TypeElement;
import javax.lang.model.type.TypeMirror;
import javax.lang.model.util.Elements;

/**
 * Writes the classes of a config group in the shape that {@code GroupDescriptor} documents: {@code
 * <Group>Descriptor}, {@code <Group>Impl} and {@code <Group>BuildTimeImpl}.
 */
final class GroupWriter {
  /** The largest number of family members declared in one method, below "code too large". */
  static final int MEMBERS_PER_METHOD = 200;

  /** The static fields of a descriptor, besides the specs of the bindings. */
  private static final List<String> DESCRIPTOR_FIELDS = asList("INSTANCE", "KEYS", "FAMILIES");

  /** The methods of a descriptor, besides the methods that build large families. */
  private static final List<String> DESCRIPTOR_METHODS =
      asList("create", "groupType", "lifecycle", "keys", "families", "readDerivedValues");

  private final Elements elements;

  /**
   * Creates a writer.
   *
   * @param elements the element utilities
   */
  GroupWriter(Elements elements) {
    this.elements = elements;
  }

  /**
   * Returns the simple name of the descriptor of a group, which the key of the group holds.
   *
   * @param group the simple name of the group
   * @return the simple name of its descriptor
   */
  static String descriptorName(String group) {
    return group + "Descriptor";
  }

  /**
   * Writes the classes of a group.
   *
   * @param group the group
   * @return the source of each class by qualified name: the descriptor, then the runtime and the
   *     build-time implementations
   */
  Map<String, String> write(Group group) {
    GroupNames names = new GroupNames(group);
    Map<String, String> sources = new LinkedHashMap<>();
    sources.put(names.qualified(names.descriptor), descriptor(group, names));
    sources.put(names.qualified(names.impl), runtimeImplementation(group, names));
    sources.put(names.qualified(names.buildTimeImpl), buildTimeImplementation(group, names));
    return sources;
  }

  /** Writes the descriptor of a group: the specs of its bindings and its factory. */
  private String descriptor(Group group, GroupNames names) {
    JavaFile file = file(group, names, false);
    for (String constant : names.constants.values()) {
      file.shadowField(constant);
    }
    for (String field : DESCRIPTOR_FIELDS) {
      file.shadowField(field);
    }
    for (String method : DESCRIPTOR_METHODS) {
      file.shadowMethod(method);
    }
    String groupType = file.type(group.element());
    SourceBuilder code = new SourceBuilder();
    annotate(code, file);
    code.open(
        "final class "
            + names.descriptor
            + " implements "
            + file.type(GROUP_DESCRIPTOR)
            + "<"
            + groupType
            + ">");
    List<Family> chunked = new ArrayList<>();
    for (Binding binding : group.bindings()) {
      String constant = names.constants.get(binding.name());
      if (binding instanceof Key) {
        Key key = (Key) binding;
        code.assignment(
            "static final "
                + file.type(KEY_SPEC)
                + "<"
                + key.type().specType(file)
                + "> "
                + constant,
            keySpec(file, names, key));
      } else if (binding instanceof Family) {
        Family family = (Family) binding;
        String declaration =
            "static final "
                + file.type(FAMILY_SPEC)
                + "<"
                + family.type().specType(file)
                + "> "
                + constant;
        if (family.members().size() <= MEMBERS_PER_METHOD) {
          List<Expr> calls = new ArrayList<>();
          for (Declaration member : family.members()) {
            calls.add(member(".member", member));
          }
          calls.addAll(familyEnd(file, names, family));
          code.assignment(declaration, chain(familyStart(file, family), calls));
        } else {
          chunked.add(family);
          code.assignment(declaration, text(specMethod(family) + "()"));
        }
      }
    }
    String keySpecs = file.type(LIST) + "<" + file.type(KEY_SPEC) + "<?>>";
    String familySpecs = file.type(LIST) + "<" + file.type(FAMILY_SPEC) + "<?>>";
    List<Key> keys = group.keys();
    List<Family> families = group.families();
    if (!group.bindings().isEmpty()) {
      code.line("");
    }
    if (!keys.isEmpty()) {
      code.assignment("private static final " + keySpecs + " KEYS", list(file, names, keys));
    }
    if (!families.isEmpty()) {
      code.assignment(
          "private static final " + familySpecs + " FAMILIES", list(file, names, families));
    }
    if (!keys.isEmpty() || !families.isEmpty()) {
      code.line("");
    }
    code.assignment(
        "static final " + names.descriptor + " INSTANCE", text("new " + names.descriptor + "()"));
    code.line("");
    code.line("private " + names.descriptor + "() {}");
    code.line("");
    String config = file.type(CONFIG);
    override(code, "public " + groupType + " create(" + config + " config)");
    code.statement(
        "return ",
        conditional(
            call(file.staticMethod(CONFIG_INTERNALS, "isBuildTime"), text("config")),
            text("new " + names.buildTimeImpl + "(config)"),
            text("new " + names.impl + "(config)")));
    code.close().line("");
    override(code, "public " + file.type(CLASS) + "<" + groupType + "> groupType()");
    code.line("return " + groupType + ".class;").close().line("");
    override(code, "public " + file.type(LIFECYCLE) + " lifecycle()");
    code.line("return " + file.staticField(LIFECYCLE, group.lifecycle()) + ";").close().line("");
    override(code, "public " + keySpecs + " keys()");
    code.line("return " + (keys.isEmpty() ? emptyList(file) : "KEYS") + ";").close().line("");
    override(code, "public " + familySpecs + " families()");
    code.line("return " + (families.isEmpty() ? emptyList(file) : "FAMILIES") + ";").close();
    code.line("");
    String readDerivedValues = "public void readDerivedValues(" + groupType + " group)";
    if (group.derivedValues().isEmpty()) {
      code.line("@Override").line(readDerivedValues + " {}");
    } else {
      override(code, readDerivedValues);
      for (DerivedValue value : group.derivedValues()) {
        code.line("group." + value.name() + "();");
      }
      code.close();
    }
    for (Family family : chunked) {
      chunks(code, file, names, family);
    }
    code.close();
    return file.render(code.toString());
  }

  /**
   * Writes the runtime implementation of a group, which resolves every key when it is created. A
   * group with derived values resolves them in a nested staging subclass first, whose derived
   * methods can read the keys and each other.
   */
  private String runtimeImplementation(Group group, GroupNames names) {
    JavaFile file = implementationFile(group, names);
    String staging = group.derivedValues().isEmpty() ? null : file.nestedType("Staging");
    String groupType = file.type(group.element());
    SourceBuilder code = new SourceBuilder();
    annotate(code, file);
    code.open("final class " + names.impl + " extends " + groupType);
    for (Binding binding : group.bindings()) {
      field(code, file, "private final ", binding.method(), nullable(binding));
    }
    for (DerivedValue value : group.derivedValues()) {
      field(code, file, "private final ", value.method(), value.nullable());
    }
    if (!group.bindings().isEmpty() || !group.derivedValues().isEmpty()) {
      code.line("");
    }
    if (staging == null) {
      resolvingConstructor(code, file, names, names.impl, group.bindings());
    } else {
      code.open(constructor(file, names.impl));
      code.line(staging + " staging = new " + staging + "(config);");
      for (Binding binding : group.bindings()) {
        code.assignment("this." + binding.name(), text("staging." + binding.name()));
      }
      for (DerivedValue value : group.derivedValues()) {
        code.assignment("this." + value.name(), text("staging." + value.name() + "()"));
      }
      code.close();
    }
    for (Binding binding : group.bindings()) {
      fieldAccessor(code, file, binding.method(), nullable(binding));
    }
    for (DerivedValue value : group.derivedValues()) {
      fieldAccessor(code, file, value.method(), value.nullable());
    }
    describe(code, file, names, group.keys());
    if (staging != null) {
      code.line("");
      annotate(code, file);
      code.open("private static final class " + staging + " extends " + groupType);
      for (Binding binding : group.bindings()) {
        field(code, file, "final ", binding.method(), nullable(binding));
      }
      derivedFields(code, file, names, group);
      code.line("");
      resolvingConstructor(code, file, names, staging, group.bindings());
      for (Binding binding : group.bindings()) {
        fieldAccessor(code, file, binding.method(), nullable(binding));
      }
      for (DerivedValue value : group.derivedValues()) {
        derivedAccessor(code, file, names, value, false);
      }
      code.close();
    }
    code.close();
    return file.render(code.toString());
  }

  /**
   * Writes the build-time implementation of a group, whose runtime key accessors throw and whose
   * derived values are computed on first access.
   */
  private String buildTimeImplementation(Group group, GroupNames names) {
    JavaFile file = implementationFile(group, names);
    String groupType = file.type(group.element());
    SourceBuilder code = new SourceBuilder();
    annotate(code, file);
    code.open("final class " + names.buildTimeImpl + " extends " + groupType);
    List<Binding> resolved = new ArrayList<>();
    List<Key> buildTimeKeys = new ArrayList<>();
    for (Binding binding : group.bindings()) {
      if (binding instanceof Family || binding.lifecycle().equals("BUILD_TIME")) {
        resolved.add(binding);
        field(code, file, "private final ", binding.method(), nullable(binding));
      }
      if (binding instanceof Key && binding.lifecycle().equals("BUILD_TIME")) {
        buildTimeKeys.add((Key) binding);
      }
    }
    derivedFields(code, file, names, group);
    if (!resolved.isEmpty() || !group.derivedValues().isEmpty()) {
      code.line("");
    }
    resolvingConstructor(code, file, names, names.buildTimeImpl, resolved);
    for (Binding binding : group.bindings()) {
      if (resolved.contains(binding)) {
        fieldAccessor(code, file, binding.method(), nullable(binding));
      } else {
        accessor(code, file, binding.method(), nullable(binding));
        code.statement(
            "throw ",
            call(
                file.staticMethod(CONFIG_INTERNALS, "runtimeKeyAtBuildTime"),
                text(names.reference(file, binding))));
        code.close();
      }
    }
    for (DerivedValue value : group.derivedValues()) {
      derivedAccessor(code, file, names, value, true);
    }
    describe(code, file, names, buildTimeKeys);
    code.close();
    return file.render(code.toString());
  }

  private JavaFile file(Group group, GroupNames names, boolean subclass) {
    JavaFile file = new JavaFile(group.packageName(), this.elements);
    for (String type : asList(group.name(), names.descriptor, names.impl, names.buildTimeImpl)) {
      file.packageType(type);
    }
    if (subclass) {
      for (Element member : this.elements.getAllMembers(group.element())) {
        ElementKind kind = member.getKind();
        if (kind.isClass() || kind.isInterface()) {
          if (!member.getModifiers().contains(PRIVATE)) {
            file.inheritType((TypeElement) member);
          }
        } else if (kind.isField()) {
          file.shadowField(member.getSimpleName().toString());
        } else if (kind == METHOD) {
          file.shadowMethod(member.getSimpleName().toString());
        }
      }
    }
    return file;
  }

  private JavaFile implementationFile(Group group, GroupNames names) {
    JavaFile file = file(group, names, true);
    file.shadowMethod("toString");
    for (String flag : names.computedFlags.values()) {
      file.shadowField(flag);
    }
    for (Binding binding : group.bindings()) {
      file.shadowField(binding.name());
    }
    for (DerivedValue value : group.derivedValues()) {
      file.shadowField(value.name());
    }
    return file;
  }

  private static void annotate(SourceBuilder code, JavaFile file) {
    code.line("@" + file.type(GENERATED));
  }

  private static Expr keySpec(JavaFile file, GroupNames names, Key key) {
    Declaration declaration = key.declaration();
    List<Expr> calls = new ArrayList<>();
    if (!declaration.aliases().isEmpty()) {
      List<Expr> aliases = new ArrayList<>();
      for (String alias : declaration.aliases()) {
        aliases.add(text(quote(alias)));
      }
      calls.add(call(".aliases", aliases));
    }
    if (declaration.sensitive()) {
      calls.add(call(".sensitive", text("true")));
    }
    if (key.defaultMethod() != null) {
      String group = file.type((TypeElement) key.method().getEnclosingElement());
      calls.add(call(".defaultValue", text(group + "." + key.defaultMethod() + "()")));
    } else if (declaration.defaultValue() != null) {
      calls.add(
          call(".defaultValue", text(key.type().defaultValue(file, declaration.defaultValue()))));
    }
    if (!key.resolution().equals("FIRST")) {
      calls.add(call(".resolution", text(file.staticField(RESOLUTION, key.resolution()))));
    }
    calls.add(call(".lifecycle", text(file.staticField(LIFECYCLE, key.lifecycle()))));
    calls.add(call(".binding", text(quote(names.binding(key)))));
    calls.add(call(".build"));
    return chain(
        call(
            file.type(KEY_SPEC) + ".builder",
            text(quote(declaration.name())),
            text(key.type().conversion(file))),
        calls);
  }

  private static Expr familyStart(JavaFile file, Family family) {
    return call(
        file.type(FAMILY_SPEC) + ".builder",
        text(quote(family.pattern())),
        text(family.type().conversion(file)));
  }

  private static List<Expr> familyEnd(JavaFile file, GroupNames names, Family family) {
    return asList(
        call(".lifecycle", text(file.staticField(LIFECYCLE, family.lifecycle()))),
        call(".binding", text(quote(names.binding(family)))),
        call(".build"));
  }

  private static Expr member(String head, Declaration member) {
    List<Expr> arguments = new ArrayList<>();
    arguments.add(text(quote(member.name())));
    if (member.sensitive()) {
      arguments.add(text("true"));
    }
    for (String alias : member.aliases()) {
      arguments.add(text(quote(alias)));
    }
    return call(head, arguments);
  }

  /** Writes the methods that build a family with too many members for one method. */
  private static void chunks(SourceBuilder code, JavaFile file, GroupNames names, Family family) {
    String builder =
        file.type(FAMILY_SPEC) + ".Builder<" + family.type().specType(file) + "> builder";
    List<Declaration> members = family.members();
    int chunks = (members.size() + MEMBERS_PER_METHOD - 1) / MEMBERS_PER_METHOD;
    code.line("");
    code.open(
        "private static "
            + file.type(FAMILY_SPEC)
            + "<"
            + family.type().specType(file)
            + "> "
            + specMethod(family)
            + "()");
    code.assignment(builder, familyStart(file, family));
    for (int chunk = 0; chunk < chunks; chunk++) {
      code.line(membersMethod(family, chunk) + "(builder);");
    }
    code.statement("return ", chain(text("builder"), familyEnd(file, names, family)));
    code.close();
    for (int chunk = 0; chunk < chunks; chunk++) {
      code.line("");
      code.open("private static void " + membersMethod(family, chunk) + "(" + builder + ")");
      int end = Math.min(members.size(), (chunk + 1) * MEMBERS_PER_METHOD);
      for (Declaration member : members.subList(chunk * MEMBERS_PER_METHOD, end)) {
        code.statement("", member("builder.member", member));
      }
      code.close();
    }
  }

  /** Returns the name of the method that builds the spec of a family with many members. */
  private static String specMethod(Family family) {
    return family.name() + "Spec";
  }

  /** Returns the name of the method that declares one chunk of the members of a family. */
  private static String membersMethod(Family family, int chunk) {
    return family.name() + "Members" + chunk;
  }

  private static Expr list(JavaFile file, GroupNames names, List<? extends Binding> bindings) {
    List<Expr> constants = new ArrayList<>();
    for (Binding binding : bindings) {
      constants.add(text(names.constants.get(binding.name())));
    }
    if (constants.size() == 1) {
      return call(file.staticMethod(COLLECTIONS, "singletonList"), constants);
    }
    return call(
        file.staticMethod(COLLECTIONS, "unmodifiableList"),
        call(file.staticMethod(ARRAYS, "asList"), constants));
  }

  private static String emptyList(JavaFile file) {
    return file.staticMethod(COLLECTIONS, "emptyList") + "()";
  }

  private static void override(SourceBuilder code, String signature) {
    code.line("@Override").open(signature);
  }

  private static void field(
      SourceBuilder code,
      JavaFile file,
      String modifiers,
      ExecutableElement method,
      String nullable) {
    code.line(
        (nullable == null ? "" : "@" + file.type(nullable) + " ")
            + modifiers
            + file.type(method.getReturnType())
            + " "
            + method.getSimpleName()
            + ";");
  }

  /** Writes the value field and the flag that memoize each derived value. */
  private static void derivedFields(
      SourceBuilder code, JavaFile file, GroupNames names, Group group) {
    for (DerivedValue value : group.derivedValues()) {
      field(code, file, "private ", value.method(), value.nullable());
      code.line("private boolean " + names.computedFlags.get(value.name()) + ";");
    }
  }

  /** Returns the signature of the constructor of a generated class, which takes the config. */
  private static String constructor(JavaFile file, String name) {
    return name + "(" + file.type(CONFIG) + " config)";
  }

  /** Writes a constructor that resolves keys and families into fields. */
  private static void resolvingConstructor(
      SourceBuilder code, JavaFile file, GroupNames names, String name, List<Binding> bindings) {
    String signature = constructor(file, name);
    if (bindings.isEmpty()) {
      code.line("@SuppressWarnings(\"unused\")").line(signature + " {}");
      return;
    }
    code.open(signature);
    for (Binding binding : bindings) {
      String resolution = binding instanceof Key ? "resolve" : "family";
      code.assignment(
          "this." + binding.name(),
          call(
              file.staticMethod(CONFIG_INTERNALS, resolution),
              text("config"),
              text(names.reference(file, binding))));
    }
    code.close();
  }

  /** Opens the override of an accessor, after a blank line. */
  private static void accessor(
      SourceBuilder code, JavaFile file, ExecutableElement method, String nullable) {
    accessor(code, file, method, nullable, false);
  }

  /** Opens the override of an accessor, after a blank line, {@code synchronized} if asked. */
  private static void accessor(
      SourceBuilder code,
      JavaFile file,
      ExecutableElement method,
      String nullable,
      boolean synchronize) {
    code.line("");
    if (nullable != null) {
      code.line("@" + file.type(nullable));
    }
    String modifiers =
        method.getModifiers().contains(PUBLIC)
            ? "public "
            : method.getModifiers().contains(PROTECTED) ? "protected " : "";
    if (synchronize) {
      modifiers += "synchronized ";
    }
    code.line("@Override");
    code.open(modifiers + file.type(method.getReturnType()) + " " + method.getSimpleName() + "()");
  }

  /** Writes the override of an accessor that returns the field of the same name. */
  private static void fieldAccessor(
      SourceBuilder code, JavaFile file, ExecutableElement method, String nullable) {
    accessor(code, file, method, nullable);
    code.line("return this." + method.getSimpleName() + ";").close();
  }

  /**
   * Writes the override of a derived method that computes it on first call, refuses {@code null}
   * unless it is nullable, and keeps the value if the computation returns.
   */
  private static void derivedAccessor(
      SourceBuilder code,
      JavaFile file,
      GroupNames names,
      DerivedValue value,
      boolean synchronize) {
    String name = value.name();
    String flag = "this." + names.computedFlags.get(name);
    TypeMirror type = value.method().getReturnType();
    accessor(code, file, value.method(), value.nullable(), synchronize);
    code.open("if (!" + flag + ")");
    code.line(file.type(type) + " value = super." + name + "();");
    if (value.nullable() == null && !type.getKind().isPrimitive()) {
      code.open("if (value == null)");
      code.statement(
          "throw ",
          call(
              "new " + file.type(NULL_POINTER_EXCEPTION),
              text(
                  quote(
                      names.group
                          + "."
                          + name
                          + "() returned null but is not annotated @Nullable"))));
      code.close();
    }
    code.line("this." + name + " = value;");
    code.line(flag + " = true;");
    code.close();
    code.line("return this." + name + ";");
    code.close();
  }

  private static void describe(
      SourceBuilder code, JavaFile file, GroupNames names, List<Key> keys) {
    List<Expr> arguments = new ArrayList<>();
    arguments.add(text(quote(names.group)));
    for (Key key : keys) {
      arguments.add(text(names.reference(file, key)));
      arguments.add(text("this." + key.name()));
    }
    code.line("");
    override(code, "public " + file.type(STRING) + " toString()");
    code.statement("return ", call(file.staticMethod(CONFIG_INTERNALS, "describe"), arguments));
    code.close();
  }

  private static String nullable(Binding binding) {
    return binding instanceof Key ? ((Key) binding).nullable() : null;
  }

  /** The names that the classes of one group use. */
  private static final class GroupNames {
    final String group;
    final String packageName;
    final String descriptor;
    final String impl;
    final String buildTimeImpl;
    final Map<String, String> computedFlags = new HashMap<>();
    final Map<String, String> constants = new HashMap<>();

    GroupNames(Group group) {
      this.group = group.name();
      this.packageName = group.packageName();
      this.descriptor = descriptorName(this.group);
      this.impl = this.group + "Impl";
      this.buildTimeImpl = this.group + "BuildTimeImpl";
      Set<String> taken = new HashSet<>(DESCRIPTOR_FIELDS);
      Set<String> fields = new HashSet<>();
      for (Binding binding : group.bindings()) {
        fields.add(binding.name());
        String constant = constant(binding.name());
        String unique = constant;
        for (int i = 2; !taken.add(unique); i++) {
          unique = constant + "_" + i;
        }
        this.constants.put(binding.name(), unique);
      }
      for (DerivedValue value : group.derivedValues()) {
        fields.add(value.name());
      }
      for (DerivedValue value : group.derivedValues()) {
        String flag = value.name() + "Computed";
        String unique = flag;
        for (int i = 2; !fields.add(unique); i++) {
          unique = flag + i;
        }
        this.computedFlags.put(value.name(), unique);
      }
    }

    /** Returns the qualified name of a class of the package of the group. */
    String qualified(String simpleName) {
      return this.packageName.isEmpty() ? simpleName : this.packageName + "." + simpleName;
    }

    String binding(Binding binding) {
      return this.group + "." + binding.name() + "()";
    }

    String reference(JavaFile file, Binding binding) {
      return file.staticField(qualified(this.descriptor), this.constants.get(binding.name()));
    }
  }
}
