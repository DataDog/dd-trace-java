package com.datadog.iast.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datadog.iast.sensitive.SensitiveHandler;
import org.junit.jupiter.api.Test;

class RangedDequeueTest {

  @Test
  void testTokenizerBasedDeque() {
    // given
    SensitiveHandler.Tokenizer tokenizer = mock(SensitiveHandler.Tokenizer.class);
    Ranged ranged = mock(Ranged.class);
    when(tokenizer.next()).thenReturn(true, false);
    when(tokenizer.current()).thenReturn(ranged);

    // when
    RangedDeque<Ranged> dequeue = RangedDeque.forTokenizer(tokenizer);

    // then
    verify(tokenizer).next();
    verify(tokenizer).current();
    assertFalse(dequeue.isEmpty());
    clearInvocations(tokenizer);

    // when
    Ranged result = dequeue.poll();

    // then
    assertSame(ranged, result);
    verify(tokenizer).next();
    verifyNoMoreInteractions(tokenizer, ranged);
    assertTrue(dequeue.isEmpty());
    clearInvocations(tokenizer);

    // when
    Ranged empty = dequeue.poll();

    // then
    verify(tokenizer).next();
    verifyNoMoreInteractions(tokenizer, ranged);
    assertNull(empty);
    assertTrue(dequeue.isEmpty());
    clearInvocations(tokenizer);

    // when
    dequeue.addFirst(ranged);

    // then
    assertFalse(dequeue.isEmpty());

    // when
    Ranged newItem = dequeue.poll();

    // then
    verify(tokenizer).next();
    verifyNoMoreInteractions(tokenizer, ranged);
    assertSame(ranged, newItem);
    assertTrue(dequeue.isEmpty());
  }

  @Test
  void testArrayBasedDeque() {
    // given
    Ranged ranged = mock(Ranged.class);
    Ranged[] array = new Ranged[] {ranged};

    // when
    RangedDeque<Ranged> dequeue = RangedDeque.forArray(array);

    // then
    assertFalse(dequeue.isEmpty());

    // when
    Ranged result = dequeue.poll();

    // then
    assertSame(ranged, result);
    assertTrue(dequeue.isEmpty());

    // when
    Ranged empty = dequeue.poll();

    // then
    assertNull(empty);
    assertTrue(dequeue.isEmpty());

    // when
    dequeue.addFirst(ranged);

    // then
    assertFalse(dequeue.isEmpty());

    // when
    Ranged newItem = dequeue.poll();

    // then
    assertSame(ranged, newItem);
    assertTrue(dequeue.isEmpty());
  }

  @Test
  void testEmptyDequeue() {
    // given
    RangedDeque<Ranged> dequeue = RangedDeque.forArray(null);

    // when
    Ranged result = dequeue.poll();

    // then
    assertNull(result);
    assertTrue(dequeue.isEmpty());
  }
}
