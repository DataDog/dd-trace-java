package com.datadog.iast;

import static com.datadog.iast.util.ObjectVisitor.State.CONTINUE;
import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static datadog.trace.api.iast.SourceTypes.GRPC_BODY;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import com.datadog.iast.propagation.PropagationModuleImpl;
import com.datadog.iast.protobuf.Test2;
import com.datadog.iast.protobuf.Test3;
import com.datadog.iast.util.ObjectVisitor;
import datadog.trace.api.iast.InstrumentationBridge;
import datadog.trace.api.iast.propagation.PropagationModule;
import datadog.trace.api.iast.telemetry.IastMetric;
import datadog.trace.api.iast.telemetry.IastMetricCollector;
import foo.bar.VisitableClass;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Predicate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class GrpcRequestMessageHandlerTest extends IastModuleImplJavaTestBase {

  private PropagationModule propagation;
  private IastMetricCollector collector;

  @BeforeEach
  void setup() {
    propagation = spy(new PropagationModuleImpl());
    InstrumentationBridge.registerIastModule(propagation);
    collector = spy(new IastMetricCollector());
    ctx.setCollector(collector);
  }

  @Test
  void theHandlerDoesNothingWithoutPropagation() {
    // given
    GrpcRequestMessageHandler handler = new GrpcRequestMessageHandler();
    clearIastModules();

    // when
    handler.apply(reqCtx, new HashMap<>());

    // then
    verifyNoInteractions(propagation, collector);
  }

  @Test
  void theHandlerDoesNothingWithNullValues() {
    // given
    GrpcRequestMessageHandler handler = new GrpcRequestMessageHandler();

    // when
    handler.apply(reqCtx, null);

    // then
    verifyNoInteractions(propagation, collector);
  }

  @Test
  @SuppressWarnings("unchecked")
  void theHandlerForwardsObjectsToThePropagationModule() {
    // given
    Map<String, String> target = new HashMap<>();
    GrpcRequestMessageHandler handler = new GrpcRequestMessageHandler();

    // when
    handler.apply(reqCtx, target);

    // then
    verify(propagation)
        .taintObjectDeeply(eq(ctx), same(target), eq(GRPC_BODY), any(Predicate.class));
  }

  @TableTest({
    "scenario                                                          | protobufVersion",
    "the handler only takes into account protobuf v.2 related messages | PROTO2         ",
    "the handler only takes into account protobuf v.3 related messages | PROTO3         "
  })
  void theHandlerOnlyTakesIntoAccountProtobufRelatedMessages(ProtobufVersion protobufVersion) {
    // given
    Object protobufMessage = protobufVersion.buildMessage();
    ObjectVisitor.Visitor visitor = mock(ObjectVisitor.Visitor.class);
    when(visitor.visit(anyString(), any())).thenReturn(CONTINUE);
    VisitableClass nonProtobufMessage = new VisitableClass();
    nonProtobufMessage.setName("test");
    Predicate<Class<?>> filter = GrpcRequestMessageHandler::visitProtobufArtifact;

    // when: the message is not a protobuf instance
    ObjectVisitor.visit(nonProtobufMessage, visitor, filter);

    // then: only the root object is visited
    verify(visitor).visit("root", nonProtobufMessage);
    verifyNoMoreInteractions(visitor);
    clearInvocations(visitor);

    // when: the message is a protobuf message
    ObjectVisitor.visit(protobufMessage, visitor, filter);

    // then: all the properties are visited
    verify(visitor).visit("root", protobufMessage);
    verify(visitor).visit("root.child_.optional_", "optional");
    verify(visitor).visit("root.child_.required_", "required");
    verify(visitor).visit("root.child_.repeated_[0]", "repeated0");
    verify(visitor).visit("root.child_.repeated_[1]", "repeated1");
    // for maps we go inside com.google.protobuf.MapField and extract properties
    verify(visitor).visit("root.child_.map_.mapData[]", "key");
    verify(visitor).visit("root.child_.map_.mapData[key]", "value");
  }

  @TableTest({
    "scenario                                                  | protobufVersion",
    "test that metrics are properly generated for protobuf v.2 | PROTO2         ",
    "test that metrics are properly generated for protobuf v.3 | PROTO3         "
  })
  void testThatMetricsAreProperlyGenerated(ProtobufVersion protobufVersion) {
    // given
    Object message = protobufVersion.buildMessage();
    GrpcRequestMessageHandler handler = new GrpcRequestMessageHandler();

    // when
    handler.apply(reqCtx, message);

    // then
    verify(collector).addMetric(IastMetric.EXECUTED_SOURCE, GRPC_BODY, 6);
  }

  @Test
  void visitProtobufArtifactHandlesClassesWithoutSuperclass() {
    // when
    boolean result = GrpcRequestMessageHandler.visitProtobufArtifact(Object.class);

    // then
    assertFalse(result);
  }

  /** Protobuf syntax version, used to build the matching test message. */
  enum ProtobufVersion {
    PROTO2,
    PROTO3;

    Object buildMessage() {
      return this == PROTO2 ? buildProto2Message() : buildProto3Message();
    }
  }

  private static Test2.Proto2Parent buildProto2Message() {
    Test2.Proto2Child child =
        Test2.Proto2Child.newBuilder()
            .setOptional("optional")
            .setRequired("required")
            .addAllRepeated(asList("repeated0", "repeated1"))
            .putMap("key", "value")
            .build();
    return Test2.Proto2Parent.newBuilder().setChild(child).build();
  }

  private static Test3.Proto3Parent buildProto3Message() {
    Test3.Proto3Child child =
        Test3.Proto3Child.newBuilder()
            .setOptional("optional")
            .setRequired("required")
            .addAllRepeated(asList("repeated0", "repeated1"))
            .putMap("key", "value")
            .build();
    return Test3.Proto3Parent.newBuilder().setChild(child).build();
  }
}
