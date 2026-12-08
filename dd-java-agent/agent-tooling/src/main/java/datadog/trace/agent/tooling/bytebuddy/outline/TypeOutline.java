package datadog.trace.agent.tooling.bytebuddy.outline;

import static datadog.trace.agent.tooling.bytebuddy.outline.AnnotationOutline.annotationOutline;
import static datadog.trace.agent.tooling.bytebuddy.outline.TypeFactory.findType;

import datadog.instrument.classmatch.ClassOutline;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.annotation.AnnotationList;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.field.FieldList;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.method.MethodList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.description.type.TypeList;
import net.bytebuddy.jar.asm.Opcodes;

/** Provides an outline of a type; i.e. the named elements making up its structure. */
final class TypeOutline extends WithName {
  private static final int ALLOWED_TYPE_MODIFIERS = 0x0000ffdf; // excludes ACC_SUPER

  static final TypeList.Generic NO_TYPES = new TypeList.Generic.Empty();
  static final AnnotationList NO_ANNOTATIONS = new AnnotationList.Empty();

  private static final FieldList<FieldDescription.InDefinedShape> NO_FIELDS =
      new FieldList.Empty<>();
  private static final MethodList<MethodDescription.InDefinedShape> NO_METHODS =
      new MethodList.Empty<>();

  private final int modifiers;
  private final String superName;
  private final String[] interfaces;

  // Members declared one by one (visitor and loaded-class parsing); created on first declaration.
  private List<AnnotationDescription> declaredAnnotations;
  private List<FieldDescription.InDefinedShape> declaredFields;
  private List<MethodDescription.InDefinedShape> declaredMethods;

  /**
   * Library outline whose fields and methods haven't been adapted yet. They are adapted on first
   * request, so an outline matched only on name and hierarchy never builds them, and the memoizer
   * can visit them with flyweights instead (see {@link OutlineMembers}).
   */
  private volatile ClassOutline pendingMembers;

  /** Fields and methods adapted from {@link #pendingMembers}; immutable once published. */
  private volatile Members members;

  /**
   * Names of the library outline's class annotations, until they are adapted. Kept apart from
   * {@link #pendingMembers} so that reading annotations, which the memoizer does first, doesn't
   * adapt every field and method.
   */
  private volatile String[] pendingAnnotations;

  /** Class annotations adapted from {@link #pendingAnnotations}; immutable once published. */
  private volatile AnnotationList annotations;

  TypeOutline(int access, String internalName, String superName, String[] interfaces) {
    super(internalName.replace('/', '.'));
    this.modifiers = access & ALLOWED_TYPE_MODIFIERS;
    this.superName = superName;
    this.interfaces = interfaces;
  }

  /** Adapts simpler {@link ClassOutline} structure to existing {@link TypeOutline}. */
  public TypeOutline(ClassOutline outline) {
    super(outline.className.replace('/', '.'));
    this.modifiers = outline.access & ALLOWED_TYPE_MODIFIERS;
    this.superName = outline.superName;
    this.interfaces = outline.interfaces;
    this.pendingMembers = outline;
    this.pendingAnnotations = outline.annotations;
  }

  /**
   * Returns the members adapted from the library outline, adapting them on first use; null for
   * outlines whose members were declared one by one.
   *
   * <p>Racing threads may each adapt the members; they build equal, immutable results, and the last
   * one published is returned from then on. {@link #members} is published before {@link
   * #pendingMembers} is cleared, so a thread that sees the cleared field always finds the published
   * members.
   */
  private Members members() {
    Members m = members;
    if (m == null) {
      ClassOutline outline = pendingMembers;
      if (outline == null) {
        return members;
      }
      m = new Members(this, outline);
      members = m;
      pendingMembers = null;
    }
    return m;
  }

  /**
   * Visits fields with a single flyweight outline, if they haven't been adapted yet; returns false
   * when the caller should use {@link #getDeclaredFields()} instead.
   */
  boolean visitPendingFields(BitSet matcherIds, BitSet memo, OutlineMembers.Visitor visitor) {
    ClassOutline outline = pendingMembers;
    if (outline == null || members != null) {
      return false;
    }
    datadog.instrument.classmatch.FieldOutline[] fields = outline.fields;
    if (fields.length > 0) {
      FieldOutline flyweight = new FieldOutline(this, fields[0]);
      visitor.visit(matcherIds, flyweight, memo);
      for (int i = 1; i < fields.length; i++) {
        visitor.visit(matcherIds, flyweight.point(fields[i]), memo);
      }
    }
    return true;
  }

  /**
   * Visits methods with a single flyweight outline, if they haven't been adapted yet; returns false
   * when the caller should use {@link #getDeclaredMethods()} instead.
   */
  boolean visitPendingMethods(BitSet matcherIds, BitSet memo, OutlineMembers.Visitor visitor) {
    ClassOutline outline = pendingMembers;
    if (outline == null || members != null) {
      return false;
    }
    datadog.instrument.classmatch.MethodOutline[] methods = outline.methods;
    if (methods.length > 0) {
      MethodOutline flyweight = new MethodOutline(this, methods[0]);
      visitor.visit(matcherIds, flyweight, memo);
      for (int i = 1; i < methods.length; i++) {
        visitor.visit(matcherIds, flyweight.point(methods[i]), memo);
      }
    }
    return true;
  }

  /** Fields and methods adapted from a library outline. */
  private static final class Members {
    final FieldList<FieldDescription.InDefinedShape> fields;
    final MethodList<MethodDescription.InDefinedShape> methods;

    Members(TypeOutline type, ClassOutline outline) {
      // sizes are known up front, so plain arrays; the Explicit lists wrap them without copying
      int fieldCount = outline.fields.length;
      if (fieldCount == 0) {
        this.fields = NO_FIELDS;
      } else {
        FieldDescription.InDefinedShape[] fieldArray =
            new FieldDescription.InDefinedShape[fieldCount];
        for (int i = 0; i < fieldCount; i++) {
          fieldArray[i] = new FieldOutline(type, outline.fields[i]);
        }
        this.fields = new FieldList.Explicit<>(fieldArray);
      }

      int methodCount = outline.methods.length;
      if (methodCount == 0) {
        this.methods = NO_METHODS;
      } else {
        MethodDescription.InDefinedShape[] methodArray =
            new MethodDescription.InDefinedShape[methodCount];
        for (int i = 0; i < methodCount; i++) {
          methodArray[i] = new MethodOutline(type, outline.methods[i]);
        }
        this.methods = new MethodList.Explicit<>(methodArray);
      }
    }
  }

  @Override
  protected TypeDescription delegate() {
    throw new IllegalStateException("Not available in outline for " + name);
  }

  @Override
  public Generic getSuperClass() {
    if (null != superName) {
      return findType(superName.replace('/', '.')).asGenericType();
    }
    return null;
  }

  @Override
  public TypeList.Generic getInterfaces() {
    if (interfaces.length == 0) {
      return NO_TYPES;
    }
    List<Generic> outlines = new ArrayList<>(interfaces.length);
    for (final String iface : interfaces) {
      outlines.add(findType(iface.replace('/', '.')).asGenericType());
    }
    return new TypeList.Generic.Explicit(outlines);
  }

  @Override
  public int getModifiers() {
    return modifiers;
  }

  @Override
  public boolean isAbstract() {
    return matchesMask(Opcodes.ACC_ABSTRACT);
  }

  @Override
  public boolean isEnum() {
    return matchesMask(Opcodes.ACC_ENUM);
  }

  @Override
  public boolean isInterface() {
    return matchesMask(Opcodes.ACC_INTERFACE);
  }

  @Override
  public boolean isAnnotation() {
    return matchesMask(Opcodes.ACC_ANNOTATION);
  }

  private boolean matchesMask(int mask) {
    return (this.getModifiers() & mask) == mask;
  }

  /**
   * Adapts the library outline's class annotations on first use, without adapting fields or
   * methods; published the same way as {@link #members()}.
   */
  @Override
  public AnnotationList getDeclaredAnnotations() {
    AnnotationList a = annotations;
    if (a != null) {
      return a;
    }
    String[] names = pendingAnnotations;
    if (names != null) {
      a = annotationList(names);
      annotations = a;
      pendingAnnotations = null;
      return a;
    }
    a = annotations; // published by a racing thread
    if (a != null) {
      return a;
    }
    return null == declaredAnnotations
        ? NO_ANNOTATIONS
        : new AnnotationList.Explicit(declaredAnnotations);
  }

  private static AnnotationList annotationList(String[] names) {
    if (names.length == 0) {
      return NO_ANNOTATIONS;
    }
    AnnotationDescription[] annotationArray = new AnnotationDescription[names.length];
    int count = 0;
    for (String name : names) {
      AnnotationDescription annotation = annotationOutline(name);
      if (annotation != null) {
        annotationArray[count++] = annotation;
      }
    }
    if (count == 0) {
      return NO_ANNOTATIONS;
    }
    return new AnnotationList.Explicit(
        count == annotationArray.length ? annotationArray : Arrays.copyOf(annotationArray, count));
  }

  @Override
  public FieldList<FieldDescription.InDefinedShape> getDeclaredFields() {
    Members m = members();
    if (m != null) {
      return m.fields;
    }
    return declaredFields == null ? NO_FIELDS : new FieldList.Explicit<>(declaredFields);
  }

  @Override
  public MethodList<MethodDescription.InDefinedShape> getDeclaredMethods() {
    Members m = members();
    if (m != null) {
      return m.methods;
    }
    return declaredMethods == null ? NO_METHODS : new MethodList.Explicit<>(declaredMethods);
  }

  void declare(AnnotationDescription annotation) {
    if (null != annotation) {
      if (null == declaredAnnotations) {
        declaredAnnotations = new ArrayList<>();
      }
      declaredAnnotations.add(annotation);
    }
  }

  void declare(FieldDescription.InDefinedShape field) {
    if (null != field) {
      if (declaredFields == null) {
        declaredFields = new ArrayList<>();
      }
      declaredFields.add(field);
    }
  }

  void declare(MethodDescription.InDefinedShape method) {
    if (null != method) {
      if (declaredMethods == null) {
        declaredMethods = new ArrayList<>();
      }
      declaredMethods.add(method);
    }
  }
}
