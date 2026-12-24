package datadog.trace.agent.tooling.bytebuddy.outline;

import static datadog.trace.agent.tooling.bytebuddy.outline.TypeFactory.findDescriptor;
import static datadog.trace.agent.tooling.bytebuddy.outline.TypeOutline.NO_ANNOTATIONS;

import java.util.ArrayList;
import java.util.List;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.annotation.AnnotationList;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.type.TypeDescription;

/**
 * Provides an outline of a field; its name, descriptor, and modifiers.
 *
 * <p>An outline can be re-pointed at another field with {@link #point}, so one instance can serve
 * as a flyweight while matching the fields of a type. A flyweight is only valid during the visit
 * that passed it; matchers must not retain it.
 */
final class FieldOutline extends FieldDescription.InDefinedShape.AbstractBase {
  private static final int ALLOWED_FIELD_MODIFIERS = 0x0000ffff;

  private final TypeDescription declaringType;

  private int modifiers;
  private String name;
  private String descriptor;

  private List<AnnotationDescription> declaredAnnotations;

  FieldOutline(TypeDescription declaringType, int access, String name, String descriptor) {
    this.declaringType = declaringType;
    this.modifiers = access & ALLOWED_FIELD_MODIFIERS;
    this.name = name;
    this.descriptor = descriptor;
  }

  FieldOutline(TypeDescription declaringType, datadog.instrument.classmatch.FieldOutline field) {
    this.declaringType = declaringType;
    point(field);
  }

  /** Points this outline at the given field of the same declaring type. */
  FieldOutline point(datadog.instrument.classmatch.FieldOutline field) {
    this.modifiers = field.access & ALLOWED_FIELD_MODIFIERS;
    this.name = field.fieldName;
    this.descriptor = field.descriptor;
    this.declaredAnnotations = null;
    return this;
  }

  @Override
  public TypeDescription getDeclaringType() {
    return declaringType;
  }

  @Override
  public int getModifiers() {
    return modifiers;
  }

  @Override
  public String getName() {
    return name;
  }

  @Override
  public String getDescriptor() {
    return descriptor;
  }

  @Override
  public TypeDescription.Generic getType() {
    return findDescriptor(descriptor).asGenericType();
  }

  @Override
  public AnnotationList getDeclaredAnnotations() {
    return null == declaredAnnotations
        ? NO_ANNOTATIONS
        : new AnnotationList.Explicit(declaredAnnotations);
  }

  void declare(AnnotationDescription annotation) {
    if (null != annotation) {
      if (null == declaredAnnotations) {
        declaredAnnotations = new ArrayList<>();
      }
      declaredAnnotations.add(annotation);
    }
  }

  /**
   * Byte Buddy's formula, but not cached: its cached hash would outlive {@link #point}, so a
   * re-pointed flyweight would keep the previous field's hash.
   */
  @Override
  public int hashCode() {
    return getDeclaringType().hashCode() + 31 * (17 + getName().hashCode());
  }
}
