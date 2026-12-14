package com.datadog.appsec.event.data;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ObjectIntrospectionJacksonContextTest {

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void missingFieldGetterFailsWithoutNullPointerException(boolean jackson2) throws Exception {
    ClassLoader classLoader = mock(ClassLoader.class);
    // Simulate a loaded JsonNode class on which get(String) cannot be resolved.
    doReturn(Object.class)
        .when(classLoader)
        .loadClass(
            jackson2
                ? "com.fasterxml.jackson.databind.JsonNode"
                : "tools.jackson.databind.JsonNode");

    Class<?> contextClass = Class.forName(ObjectIntrospection.class.getName() + "$JacksonContext");
    Constructor<?> constructor =
        contextClass.getDeclaredConstructor(ClassLoader.class, boolean.class);
    constructor.setAccessible(true);
    Object context = constructor.newInstance(classLoader, jackson2);
    Method getField = contextClass.getDeclaredMethod("getField", Object.class, String.class);
    getField.setAccessible(true);

    InvocationTargetException failure =
        assertThrows(
            InvocationTargetException.class, () -> getField.invoke(context, new Object(), "key"));

    IllegalStateException cause = assertInstanceOf(IllegalStateException.class, failure.getCause());
    assertEquals("Could not resolve java.lang.Object.get(String)", cause.getMessage());
  }
}
