package datadog.trace.agent.tooling.bytebuddy.outline;

import java.util.BitSet;
import net.bytebuddy.description.field.FieldDescription;
import net.bytebuddy.description.method.MethodDescription;
import net.bytebuddy.description.type.TypeDescription;

/**
 * Visits the declared fields and methods of a type for matching.
 *
 * <p>Members of an outline that haven't been adapted yet are visited with one flyweight outline per
 * kind, re-pointed at each member in turn, instead of adapting every member into its own object.
 * Members are only valid during the visit that passed them; visitors must not retain them.
 */
public final class OutlineMembers {
  private OutlineMembers() {}

  /** Receives each member along with the caller's context. */
  public interface Visitor {
    void visit(BitSet matcherIds, Object member, BitSet memo);
  }

  public static void visitFields(
      TypeDescription type, BitSet matcherIds, BitSet memo, Visitor visitor) {
    TypeOutline outline = outlineOf(type);
    if (null == outline || !outline.visitPendingFields(matcherIds, memo, visitor)) {
      for (FieldDescription.InDefinedShape field : type.getDeclaredFields()) {
        visitor.visit(matcherIds, field, memo);
      }
    }
  }

  public static void visitMethods(
      TypeDescription type, BitSet matcherIds, BitSet memo, Visitor visitor) {
    TypeOutline outline = outlineOf(type);
    if (null == outline || !outline.visitPendingMethods(matcherIds, memo, visitor)) {
      for (MethodDescription.InDefinedShape method : type.getDeclaredMethods()) {
        visitor.visit(matcherIds, method, memo);
      }
    }
  }

  /** Unwraps lazy and caching descriptions down to an outline, if that's what backs the type. */
  private static TypeOutline outlineOf(TypeDescription type) {
    if (type instanceof TypeFactory.LazyType) {
      type = ((TypeFactory.LazyType) type).doResolve(true);
    }
    if (type instanceof CachingType) {
      type = ((CachingType) type).delegate();
    }
    return type instanceof TypeOutline ? (TypeOutline) type : null;
  }
}
