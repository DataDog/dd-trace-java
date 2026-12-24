package datadog.trace.agent.tooling.bytebuddy.outline;

import static datadog.trace.agent.tooling.bytebuddy.outline.AnnotationOutline.annotationOutline;
import static datadog.trace.agent.tooling.bytebuddy.outline.TypeFactory.findDescriptor;
import static datadog.trace.agent.tooling.bytebuddy.outline.TypeOutline.NO_ANNOTATIONS;
import static datadog.trace.agent.tooling.bytebuddy.outline.TypeOutline.NO_TYPES;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.annotation.AnnotationList;
import net.bytebuddy.description.annotation.AnnotationValue;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.method.ParameterDescription;
import net.bytebuddy.description.method.ParameterList;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.description.type.TypeList;

/**
 * Provides an outline of a method; its name, descriptor, and modifiers.
 *
 * <p>An outline can be re-pointed at another method with {@link #point}, so one instance can serve
 * as a flyweight while matching the methods of a type. A flyweight is only valid during the visit
 * that passed it; matchers must not retain it (or anything derived from it, like its parameters).
 */
final class MethodOutline extends MethodDescription.InDefinedShape.AbstractBase {
  private static final int ALLOWED_METHOD_MODIFIERS = 0x0000ffff;

  private static final ParameterList<ParameterDescription.InDefinedShape> NO_PARAMETERS =
      new ParameterList.Empty<>();

  private final TypeDescription declaringType;

  private String descriptor;
  private int modifiers;
  private String name;

  /** Names of annotations of interest, adapted on request; null when declared one by one. */
  /** Annotation names from a library outline, adapted on first request; null otherwise. */
  private String[] annotationNames;

  /**
   * Annotations adapted from {@link #annotationNames}, published once. Adapted outlines are shared
   * between threads, so the list is built locally and published whole: {@code AnnotationList
   * .Explicit} holds it in a final field, so a thread that sees the reference sees the complete
   * list without a volatile, and racing threads at worst build equal lists. A flyweight resets it
   * on every {@link #point}, which stays a plain write.
   */
  private AnnotationList adaptedAnnotations;

  /** Annotations declared one at a time by the visitor parser. */
  private List<AnnotationDescription> declaredAnnotations;

  MethodOutline(TypeDescription declaringType, int access, String name, String descriptor) {
    this.declaringType = declaringType;
    this.modifiers = access & ALLOWED_METHOD_MODIFIERS;
    this.name = name;
    this.descriptor = descriptor;
  }

  MethodOutline(TypeDescription declaringType, datadog.instrument.classmatch.MethodOutline method) {
    this.declaringType = declaringType;
    point(method);
  }

  /** Points this outline at the given method of the same declaring type. */
  MethodOutline point(datadog.instrument.classmatch.MethodOutline method) {
    this.modifiers = method.access & ALLOWED_METHOD_MODIFIERS;
    this.name = method.methodName;
    this.descriptor = method.descriptor;
    this.annotationNames = method.annotations;
    this.adaptedAnnotations = null;
    return this;
  }

  @Override
  public TypeDescription getDeclaringType() {
    return declaringType;
  }

  @Override
  public String getDescriptor() {
    return descriptor;
  }

  @Override
  public ParameterList<ParameterDescription.InDefinedShape> getParameters() {
    int parameterCount = 0;
    int parameterStart = 1;
    if (descriptor.charAt(parameterStart) == ')') {
      return NO_PARAMETERS;
    }
    List<ParameterDescription.InDefinedShape> outlines = new ArrayList<>();
    while (descriptor.charAt(parameterStart) != ')') {
      int parameterEnd = parameterStart;
      while (descriptor.charAt(parameterEnd) == '[') {
        parameterEnd++;
      }
      if (descriptor.charAt(parameterEnd) == 'L') {
        parameterEnd = Math.max(parameterEnd, descriptor.indexOf(';', parameterEnd));
      }
      outlines.add(new ParameterOutline(parameterCount++, parameterStart, ++parameterEnd));
      parameterStart = parameterEnd;
    }
    return new ParameterList.Explicit<>(outlines);
  }

  @Override
  public TypeDescription.Generic getReturnType() {
    return findDescriptor(descriptor.substring(descriptor.lastIndexOf(')') + 1)).asGenericType();
  }

  @Override
  public AnnotationValue<?, ?> getDefaultValue() {
    return AnnotationValue.UNDEFINED;
  }

  @Override
  public String getInternalName() {
    return name;
  }

  @Override
  public TypeList.Generic getTypeVariables() {
    return NO_TYPES;
  }

  @Override
  public int getModifiers() {
    return modifiers;
  }

  @Override
  public AnnotationList getDeclaredAnnotations() {
    AnnotationList adapted = adaptedAnnotations;
    if (adapted != null) {
      return adapted;
    }
    if (annotationNames != null) {
      adapted = adaptAnnotations(annotationNames);
      adaptedAnnotations = adapted;
      return adapted;
    }
    return null == declaredAnnotations
        ? NO_ANNOTATIONS
        : new AnnotationList.Explicit(declaredAnnotations);
  }

  /** Outlines of the annotations of interest among the given names, as one immutable list. */
  private static AnnotationList adaptAnnotations(String[] names) {
    if (names.length == 0) {
      return NO_ANNOTATIONS;
    }
    AnnotationDescription[] annotations = new AnnotationDescription[names.length];
    int count = 0;
    for (String name : names) {
      AnnotationDescription annotation = annotationOutline(name);
      if (annotation != null) {
        annotations[count++] = annotation;
      }
    }
    if (count == 0) {
      return NO_ANNOTATIONS;
    }
    return new AnnotationList.Explicit(
        Arrays.asList(
            count == annotations.length ? annotations : Arrays.copyOf(annotations, count)));
  }

  /**
   * Byte Buddy's formula, but not cached: its cached hash would outlive {@link #point}, so a
   * re-pointed flyweight would keep the previous method's hash.
   */
  @Override
  public int hashCode() {
    int hashCode = 17 + getDeclaringType().hashCode();
    hashCode = 31 * hashCode + getInternalName().hashCode();
    hashCode = 31 * hashCode + getReturnType().asErasure().hashCode();
    return 31 * hashCode + getParameters().asTypeList().asErasures().hashCode();
  }

  @Override
  public TypeList.Generic getExceptionTypes() {
    return NO_TYPES;
  }

  void declare(AnnotationDescription annotation) {
    if (null != annotation) {
      if (null == declaredAnnotations) {
        declaredAnnotations = new ArrayList<>();
      }
      declaredAnnotations.add(annotation);
    }
  }

  class ParameterOutline extends ParameterDescription.InDefinedShape.AbstractBase {
    private final int index;
    private final int parameterStart;
    private final int parameterEnd;

    ParameterOutline(int index, int parameterStart, int parameterEnd) {
      this.index = index;
      this.parameterStart = parameterStart;
      this.parameterEnd = parameterEnd;
    }

    @Override
    public int getIndex() {
      return index;
    }

    @Override
    public TypeDescription.Generic getType() {
      return findDescriptor(descriptor.substring(parameterStart, parameterEnd)).asGenericType();
    }

    @Override
    public MethodDescription.InDefinedShape getDeclaringMethod() {
      return MethodOutline.this;
    }

    @Override
    public boolean hasModifiers() {
      return false;
    }

    @Override
    public boolean isNamed() {
      return false;
    }

    @Override
    public AnnotationList getDeclaredAnnotations() {
      return NO_ANNOTATIONS;
    }
  }
}
