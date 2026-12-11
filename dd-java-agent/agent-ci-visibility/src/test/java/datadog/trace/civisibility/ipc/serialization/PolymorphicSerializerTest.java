package datadog.trace.civisibility.ipc.serialization;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import java.nio.ByteBuffer;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class PolymorphicSerializerTest {
  @ParameterizedTest(name = "{0}")
  @MethodSource("polymorphicSerializationArguments")
  void polymorphicSerialization(String description, Parent original) {
    // given
    PolymorphicSerializer<Parent> serializer =
        new PolymorphicSerializer<>(ChildA.class, ChildB.class);
    // when
    Serializer serializerOutput = new Serializer();
    serializer.serialize(original, serializerOutput);
    ByteBuffer buffer = serializerOutput.flush();
    Parent copy = serializer.deserialize(buffer);
    // then
    assertEquals(original, copy);
  }

  static Stream<Arguments> polymorphicSerializationArguments() {
    return Stream.of(
        arguments("null", null),
        arguments("child A", new ChildA(123)),
        arguments("child B", new ChildB("test"))
    );
  }

  private interface Parent extends SerializableType {
  }

  private static class ChildA implements Parent {
    private final int intField;

    ChildA(int intField) {
      this.intField = intField;
    }

    @Override
    public void serialize(Serializer serializer) {
      serializer.write(intField);
    }

    static ChildA deserialize(ByteBuffer buffer) {
      return new ChildA(Serializer.readInt(buffer));
    }

    @Override
    public boolean equals(Object other) {
      return other != null
          && getClass() == other.getClass()
          && intField == ((ChildA) other).intField;
    }

    @Override
    public int hashCode() {
      return intField;
    }
  }

  private static class ChildB implements Parent {
    private final String stringField;

    ChildB(String stringField) {
      this.stringField = stringField;
    }

    @Override
    public void serialize(Serializer serializer) {
      serializer.write(stringField);
    }

    static ChildB deserialize(ByteBuffer buffer) {
      return new ChildB(Serializer.readString(buffer));
    }

    @Override
    public boolean equals(Object other) {
      return other != null
          && getClass() == other.getClass()
          && stringField.equals(((ChildB) other).stringField);
    }

    @Override
    public int hashCode() {
      return stringField.hashCode();
    }
  }
}
