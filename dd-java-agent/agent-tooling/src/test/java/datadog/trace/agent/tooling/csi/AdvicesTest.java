package datadog.trace.agent.tooling.csi;

import static java.util.Arrays.asList;
import static java.util.Collections.singletonList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import datadog.trace.agent.tooling.bytebuddy.csi.Advices;
import datadog.trace.agent.tooling.bytebuddy.csi.ConstantPool;
import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.jar.asm.Opcodes;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.converter.ConvertWith;
import org.tabletest.junit.TableTest;

class AdvicesTest extends BaseCallSiteTest {

  @Test
  void testEmptyAdvices() {
    // setup
    Advices advices = Advices.fromCallSites();

    // when
    boolean empty = advices.isEmpty();

    // then
    assertTrue(empty);
    assertSame(Advices.EMPTY, advices);
  }

  @Test
  void testNonEmptyAdvices() throws NoSuchMethodException {
    // setup
    Pointcut pointcut = stringConcatPointcut();
    Advices advices = Advices.fromCallSites(mockCallSites(mock(InvokeAdvice.class), pointcut));

    // when
    boolean empty = advices.isEmpty();

    // then
    assertFalse(empty);
  }

  @Test
  void testAdvicesForType() throws NoSuchMethodException {
    // setup
    Pointcut pointcut = stringConcatPointcut();
    Advices advices = Advices.fromCallSites(mockCallSites(mock(InvokeAdvice.class), pointcut));

    // when
    CallSiteAdvice existing =
        advices.findAdvice(pointcut.type, pointcut.method, pointcut.descriptor);

    // then
    assertNotNull(existing);

    // when
    CallSiteAdvice notFound =
        advices.findAdvice("java/lang/Integer", pointcut.method, pointcut.descriptor);

    // then
    assertNull(notFound);
  }

  @Test
  void testMultipleAdvicesForType() throws NoSuchMethodException {
    // setup
    Pointcut startsWith1 =
        buildPointcut(String.class.getDeclaredMethod("startsWith", String.class));
    Pointcut startsWith2 =
        buildPointcut(String.class.getDeclaredMethod("startsWith", String.class, int.class));
    Advices advices =
        Advices.fromCallSites(
            mockCallSites(mock(InvokeAdvice.class), startsWith1),
            mockCallSites(mock(InvokeAdvice.class), startsWith2));

    // when
    CallSiteAdvice startsWith1Found =
        advices.findAdvice(startsWith1.type, startsWith1.method, startsWith1.descriptor);

    // then
    assertNotNull(startsWith1Found);

    // when
    CallSiteAdvice startsWith2Found =
        advices.findAdvice(startsWith2.type, startsWith2.method, startsWith2.descriptor);

    // then
    assertNotNull(startsWith2Found);
  }

  @Test
  void testHelperClassNames() throws NoSuchMethodException {
    // setup
    CallSites concatAdvice =
        mockCallSites(
            mock(InvokeAdvice.class), stringConcatPointcut(), "foo.bar.Helper1", "foo.bar.Helper2");
    CallSites digestAdvice =
        mockCallSites(
            mock(InvokeAdvice.class), messageDigestGetInstancePointcut(), "foo.bar.Helper3");
    Advices advices = Advices.fromCallSites(asList(concatAdvice, digestAdvice));

    // when
    String[] helpers = advices.getHelpers();

    // then
    assertTrue(
        asList(helpers)
            .containsAll(asList("foo.bar.Helper1", "foo.bar.Helper2", "foo.bar.Helper3")));
  }

  @Test
  void testAdvicesWithDuplicatedPointcut() throws NoSuchMethodException {
    // setup
    Pointcut pointcut = stringConcatPointcut();

    // when
    // then
    assertThrows(
        UnsupportedOperationException.class,
        () ->
            Advices.fromCallSites(
                mockCallSites(mock(InvokeAdvice.class), pointcut),
                mockCallSites(mock(InvokeAdvice.class), pointcut)));
  }

  @Test
  void testNoOpAdviceInstrospector() {
    // setup
    Advices.AdviceIntrospector introspector =
        Advices.AdviceIntrospector.NoOpAdviceInstrospector.INSTANCE;
    Advices advices = Advices.fromCallSites();

    // when
    Advices result = introspector.findAdvices(advices, null, null, null, (Advices.Listener[]) null);

    // then
    assertSame(advices, result);
  }

  @TableTest({
    "scenario                  | pointcut                 | emptyAdvices | adviceFound",
    "String.concat             | stringConcat             | false        | true       ",
    "MessageDigest.getInstance | messageDigestGetInstance | true         | false      "
  })
  void testConstantPoolIntrospector(
      @ConvertWith(PointcutConverter.class) Pointcut pointcut,
      boolean emptyAdvices,
      boolean adviceFound) {
    // setup
    CallSites advice = mockCallSites(mock(InvokeAdvice.class), pointcut);
    Advices advices = Advices.fromCallSites(advice);
    Advices.AdviceIntrospector introspector =
        Advices.AdviceIntrospector.ConstantPoolInstrospector.INSTANCE;
    ClassLoader classLoader = StringConcatExample.class.getClassLoader();
    TypeDescription type = new TypeDescription.ForLoadedType(StringConcatExample.class);

    // when
    Advices result =
        introspector.findAdvices(advices, mock(DynamicType.Builder.class), type, classLoader);
    boolean found = result.findAdvice(pointcut.type, pointcut.method, pointcut.descriptor) != null;

    // then
    assertEquals(emptyAdvices, result.isEmpty());
    assertEquals(adviceFound, found);
  }

  @Test
  void anOwnerAndANameFromDifferentCallsAreNotAMatch() {
    // StringConcatExample references org/slf4j/Logger and calls String.concat, so both strings are
    // in its constant pool and the pre-check passes; no method reference pairs them, so parsing the
    // constant pool rejects the class
    Pointcut loggerConcat =
        new Pointcut("org/slf4j/Logger", "concat", "(Ljava/lang/String;)Ljava/lang/String;");
    Advices advices = Advices.fromCallSites(mockCallSites(mock(InvokeAdvice.class), loggerConcat));
    TypeDescription type = new TypeDescription.ForLoadedType(StringConcatExample.class);

    Advices result =
        Advices.AdviceIntrospector.ConstantPoolInstrospector.INSTANCE.findAdvices(
            advices,
            mock(DynamicType.Builder.class),
            type,
            StringConcatExample.class.getClassLoader());

    assertTrue(result.isEmpty());
  }

  @Test
  void listenersSeeTheConstantPoolOfClassesThatMatchNoAdvice() throws NoSuchMethodException {
    // with a listener, every class's constant pool is still parsed and passed to it, so the
    // sieve's pre-check is not used; StringConcatExample calls nothing from MessageDigest
    Advices.Listener listener = mock(Advices.Listener.class);
    Advices advices =
        Advices.fromCallSites(
            singletonList(
                mockCallSites(mock(InvokeAdvice.class), messageDigestGetInstancePointcut())),
            listener);
    TypeDescription type = new TypeDescription.ForLoadedType(StringConcatExample.class);

    Advices result =
        Advices.AdviceIntrospector.ConstantPoolInstrospector.INSTANCE.findAdvices(
            advices,
            mock(DynamicType.Builder.class),
            type,
            StringConcatExample.class.getClassLoader(),
            listener);

    assertTrue(result.isEmpty());
    verify(listener).onConstantPool(eq(type), any(ConstantPool.class), any(byte[].class));
  }

  @Test
  void aClassReferencingNoAdvisedPairIsRejectedBeforeItsConstantPoolIsParsed(@TempDir Path dir)
      throws IOException, NoSuchMethodException {
    // The class file's only method reference points at missing entries, so parsing its constant
    // pool to look up advices throws. The sieve skips method references without following them
    // and finds no advised owner or name, so the class must be rejected before that parse.
    Files.write(dir.resolve("Unparseable.class"), unparseableClassFile());
    Advices advices =
        Advices.fromCallSites(
            mockCallSites(mock(InvokeAdvice.class), messageDigestGetInstancePointcut()));
    TypeDescription type =
        new TypeDescription.Latent(
            "Unparseable", Opcodes.ACC_PUBLIC, TypeDescription.Generic.OBJECT);

    try (URLClassLoader loader = new URLClassLoader(new URL[] {dir.toUri().toURL()}, null)) {
      Advices result =
          Advices.AdviceIntrospector.ConstantPoolInstrospector.INSTANCE.findAdvices(
              advices, mock(DynamicType.Builder.class), type, loader);

      assertTrue(result.isEmpty());
    }
  }

  /** A class file whose constant pool holds a method reference to entries that don't exist. */
  private static byte[] unparseableClassFile() throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    DataOutputStream out = new DataOutputStream(bytes);
    out.writeInt(0xCAFEBABE);
    out.writeShort(0); // minor version
    out.writeShort(52); // major version
    out.writeShort(3); // constant pool count: entries 1 and 2
    out.writeByte(10); // #1 CONSTANT_Methodref
    out.writeShort(99); // class_index: missing
    out.writeShort(99); // name_and_type_index: missing
    out.writeByte(1); // #2 CONSTANT_Utf8
    out.writeUTF("x");
    out.flush();
    return bytes.toByteArray();
  }
}
