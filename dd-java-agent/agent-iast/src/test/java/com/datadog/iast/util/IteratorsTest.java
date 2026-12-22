package com.datadog.iast.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import org.tabletest.junit.TableTest;

class IteratorsTest {

  @TableTest({
    "scenario      | head  | tail         | expected           ",
    "null tail     | hello |              | [hello]            ",
    "empty tail    | hello | []           | [hello]            ",
    "single tail   | hello | [World!]     | [hello, World!]    ",
    "multiple tail | hello | [World, '!'] | [hello, World, '!']"
  })
  void headedArrayIterator(String head, String[] tail, List<String> expected) {
    // when
    Iterator<String> iterator = Iterators.of(head, tail);

    // then
    assertIteratesExactly(expected, iterator);
  }

  @TableTest({
    "scenario       | array               | expected           ",
    "null array     |                     | []                 ",
    "empty array    | []                  | []                 ",
    "single item    | [hello]             | [hello]            ",
    "multiple items | [hello, World, '!'] | [hello, World, '!']"
  })
  void arrayIterator(String[] array, List<String> expected) {
    // when
    Iterator<String> iterator = Iterators.of(array);

    // then
    assertIteratesExactly(expected, iterator);
  }

  @TableTest({
    "scenario            | iterators              | expected          ",
    "single iterator     | [[1, 2, 3]]            | [1, 2, 3]         ",
    "with empty iterator | [[1, 2, 3], []]        | [1, 2, 3]         ",
    "multiple iterators  | [[1, 2, 3], [4, 5, 6]] | [1, 2, 3, 4, 5, 6]"
  })
  void joinedIterator(List<List<String>> iterators, List<String> expected) {
    // given
    Iterator<?>[] toJoin = new Iterator<?>[iterators.size()];
    for (int index = 0; index < toJoin.length; index++) {
      toJoin[index] = iterators.get(index).iterator();
    }

    // when
    Iterator<?> iterator = Iterators.join(toJoin);

    // then
    assertIteratesExactly(expected, iterator);
  }

  private static void assertIteratesExactly(List<String> expected, Iterator<?> iterator) {
    for (String expectedNext : expected) {
      assertTrue(iterator.hasNext());
      assertEquals(expectedNext, iterator.next());
    }
    assertFalse(iterator.hasNext());
    assertThrows(NoSuchElementException.class, iterator::next);
  }
}
