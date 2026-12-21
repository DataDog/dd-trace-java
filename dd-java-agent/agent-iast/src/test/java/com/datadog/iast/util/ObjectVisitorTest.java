package com.datadog.iast.util;

import static com.datadog.iast.util.ObjectVisitor.State.CONTINUE;
import static java.util.Arrays.asList;
import static java.util.Collections.singletonMap;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import foo.bar.VisitableClass;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ObjectVisitorTest {

  private ObjectVisitor.Visitor visitor;

  @BeforeEach
  void setup() {
    visitor = mock(ObjectVisitor.Visitor.class);
    when(visitor.visit(anyString(), any())).thenReturn(CONTINUE);
  }

  @Test
  void testVisitingSimpleType() {
    // given
    String target = "123";

    // when
    ObjectVisitor.visit(target, visitor, cls -> false); // do not introspect objects

    // then
    verify(visitor).visit("root", target);
    verifyNoMoreInteractions(visitor);
  }

  @Test
  void testVisitingCollection() {
    // given
    List<String> target = asList("1", "2", "3");

    // when
    ObjectVisitor.visit(target, visitor, Collection.class::isAssignableFrom);

    // then
    for (int index = 0; index < target.size(); index++) {
      verify(visitor).visit("root[" + index + "]", target.get(index));
    }
    verifyNoMoreInteractions(visitor);
  }

  @Test
  void testVisitingIterable() {
    // given
    List<String> wrapped = asList("1", "2", "3");
    Iterable<String> target = wrapped::iterator;

    // when
    ObjectVisitor.visit(target, visitor, Iterable.class::isAssignableFrom);

    // then
    for (int index = 0; index < wrapped.size(); index++) {
      verify(visitor).visit("root[" + index + "]", wrapped.get(index));
    }
    verifyNoMoreInteractions(visitor);
  }

  @Test
  void testVisitingMap() {
    // given
    Map<String, String> target = singletonMap("a", "b");

    // when
    ObjectVisitor.visit(target, visitor, Map.class::isAssignableFrom);

    // then
    for (String key : target.keySet()) {
      verify(visitor).visit("root[]", key);
    }
    for (Map.Entry<String, String> entry : target.entrySet()) {
      verify(visitor).visit("root[" + entry.getKey() + "]", entry.getValue());
    }
    verifyNoMoreInteractions(visitor);
  }

  @Test
  void testVisitingIgnoredObject() {
    // given
    Map<String, String> target = new HashMap<>(singletonMap("a", "b"));

    // when
    ObjectVisitor.visit(target, visitor, cls -> false);

    // then
    verifyNoInteractions(visitor);
  }

  @Test
  void testMaxDepth() {
    // given
    Map<String, Map<String, List<String>>> target =
        singletonMap("a", singletonMap("b", asList("c", "d")));
    Predicate<Class<?>> predicate =
        cls -> Map.class.isAssignableFrom(cls) || Collection.class.isAssignableFrom(cls);

    // when
    ObjectVisitor.visit(target, visitor, predicate, 2, Integer.MAX_VALUE);

    // then
    verify(visitor).visit("root[]", "a");
    verify(visitor).visit("root[a][]", "b");
    verifyNoMoreInteractions(visitor);
  }

  @Test
  void testMaxObjects() {
    // given
    List<Integer> target = asList(1, 2, 3);
    Predicate<Class<?>> predicate = Collection.class::isAssignableFrom;

    // when: we visit at most two objects
    ObjectVisitor.visit(target, visitor, predicate, Integer.MAX_VALUE, 2);

    // then: we visit the array and its first element
    verify(visitor).visit("root[0]", 1);
    verifyNoMoreInteractions(visitor);
  }

  @Test
  void testCycles() {
    // given
    VisitableClass target = new VisitableClass();
    target.setName("cycle");
    target.setCycle(target);
    Predicate<Class<?>> predicate = VisitableClass.class::isAssignableFrom;

    // when: we visit a class with a self reference
    ObjectVisitor.visit(target, visitor, predicate, Integer.MAX_VALUE, Integer.MAX_VALUE);

    // then: we only visit the class once
    verify(visitor).visit("root", target);
    verify(visitor).visit("root.name", "cycle");
    verifyNoMoreInteractions(visitor);
  }
}
