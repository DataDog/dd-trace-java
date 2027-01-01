package com.datadog.iast;

import static com.datadog.iast.test.TaintedObjectsUtils.noOpTaintedObjects;
import static datadog.trace.api.config.AppSecConfig.APPSEC_ENABLED;
import static datadog.trace.api.config.IastConfig.IAST_CONTEXT_MODE;
import static datadog.trace.api.config.IastConfig.IAST_ENABLED;
import static datadog.trace.api.gateway.RequestContextSlot.IAST;
import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.clearIastModules;
import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.getIastModule;
import static datadog.trace.api.iast.InstrumentationBridgeTestHelper.getIastModules;
import static java.util.Arrays.asList;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import com.datadog.iast.taint.TaintedObjects;
import datadog.trace.api.gateway.CallbackProvider;
import datadog.trace.api.gateway.Events;
import datadog.trace.api.gateway.Flow;
import datadog.trace.api.gateway.IGSpanInfo;
import datadog.trace.api.gateway.InstrumentationGateway;
import datadog.trace.api.gateway.RequestContext;
import datadog.trace.api.gateway.SubscriptionService;
import datadog.trace.api.iast.IastContext;
import datadog.trace.api.iast.IastModule;
import datadog.trace.api.iast.sink.ApplicationModule;
import datadog.trace.api.iast.sink.HstsMissingHeaderModule;
import datadog.trace.api.iast.sink.HttpResponseHeaderModule;
import datadog.trace.api.iast.sink.InsecureCookieModule;
import datadog.trace.api.iast.sink.NoHttpOnlyCookieModule;
import datadog.trace.api.iast.sink.NoSameSiteCookieModule;
import datadog.trace.api.iast.sink.StacktraceLeakModule;
import datadog.trace.api.iast.sink.XContentTypeModule;
import datadog.trace.api.internal.TraceSegment;
import datadog.trace.bootstrap.Agent;
import datadog.trace.test.junit.utils.config.WithConfig;
import datadog.trace.test.junit.utils.config.WithConfigExtension;
import datadog.trace.test.logging.TestLogCollector;
import datadog.trace.test.util.DDJavaSpecification;
import java.lang.instrument.Instrumentation;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.tabletest.junit.TableTest;

class IastSystemTest extends DDJavaSpecification {
  private static final List<Class<? extends IastModule>> OPT_OUT_MODULES = asList(
      HttpResponseHeaderModule.class,
      InsecureCookieModule.class,
      NoHttpOnlyCookieModule.class,
      NoSameSiteCookieModule.class,
      HstsMissingHeaderModule.class,
      XContentTypeModule.class,
      ApplicationModule.class,
      StacktraceLeakModule.class
  );

  @BeforeEach
  void setup() {
    clearIastModules();
  }

  @AfterEach
  void cleanup() {
    TestLogCollector.disable();
  }

  @Test
  void start() {
    // given
    TestLogCollector.enable();
    InstrumentationGateway ig = new InstrumentationGateway();
    SubscriptionService ss = spy(ig.getSubscriptionService(IAST));
    CallbackProvider cbp = ig.getCallbackProvider(IAST);
    TraceSegment traceSegment = mock(TraceSegment.class);
    TaintedObjects taintedObjects = noOpTaintedObjects();
    IastRequestContext iastContext = spy(new IastRequestContext(taintedObjects));
    RequestContext reqCtx = mock(RequestContext.class);
    when(reqCtx.getTraceSegment()).thenReturn(traceSegment);
    when(reqCtx.getData(IAST)).thenReturn(iastContext);
    IGSpanInfo igSpanInfo = mock(IGSpanInfo.class);
    // when
    IastSystem.start(ss);
    // then
    verify(ss).registerCallback(eq(Events.get().requestStarted()), any());
    verify(ss).registerCallback(eq(Events.get().requestEnded()), any());
    verify(ss).registerCallback(eq(Events.get().requestHeader()), any());
    verify(ss).registerCallback(eq(Events.get().httpRoute()), any());
    verify(ss).registerCallback(eq(Events.get().grpcServerRequestMessage()), any());
    verifyNoMoreInteractions(ss, traceSegment, iastContext, igSpanInfo);
    assertTrue(TestLogCollector
      .drainCapturedLogs()
      .stream()
      .anyMatch(log -> log.message.contains("IAST is starting"))
    );
    // when
    Supplier<Flow<Object>> startCallback = cbp.getCallback(Events.get().requestStarted());
    BiFunction<RequestContext, IGSpanInfo, Flow<Void>> endCallback =
        cbp.getCallback(Events.get().requestEnded());
    // then
    assertNotNull(startCallback);
    assertNotNull(endCallback);
    verifyNoMoreInteractions(ss, traceSegment, iastContext, igSpanInfo);
    // when
    doReturn("nosniff").when(iastContext).getxContentTypeOptions();
    doReturn("max-age=35660").when(iastContext).getStrictTransportSecurity();
    startCallback.get();
    endCallback.apply(reqCtx, igSpanInfo);
    // then
    verify(iastContext).getTaintedObjects();
    verify(iastContext).setTaintedObjects(any());
    verify(iastContext).getMetricCollector();
    verify(traceSegment).setTagTop("_dd.iast.enabled", 1);
    verify(iastContext).getxContentTypeOptions();
    verify(iastContext).getStrictTransportSecurity();
    verify(iastContext).getAuthorization();
    verifyNoMoreInteractions(ss, traceSegment, iastContext, igSpanInfo);
  }

  @Test
  @WithConfig(key = IAST_ENABLED, value = "false")
  void startDisabled() {
    // setup
    SubscriptionService ss = mock(SubscriptionService.class);
    // when
    IastSystem.start(ss);
    // then
    verifyNoInteractions(ss);
  }

  @TableTest({
    "scenario | mode    | providerClass                               ",
    "global   | GLOBAL  | com.datadog.iast.IastGlobalContext$Provider ",
    "request  | REQUEST | com.datadog.iast.IastRequestContext$Provider"
  })
  void startContextMode(IastContext.Mode mode, Class<?> providerClass)
      throws ReflectiveOperationException {
    // setup
    WithConfigExtension.injectSysConfig(IAST_CONTEXT_MODE, mode.name());
    InstrumentationGateway ig = new InstrumentationGateway();
    SubscriptionService ss = spy(ig.getSubscriptionService(IAST));
    // when
    IastSystem.start(ss);
    // then
    assertInstanceOf(providerClass, registeredContextProvider());
  }

  @TableTest({
    "scenario                       | iast  | appsec | optOut",
    "iast unset, appsec unset       |       |        | false ",
    "iast unset, appsec enabled     |       | true   | true  ",
    "iast unset, appsec disabled    |       | false  | false ",
    "iast enabled, appsec unset     | true  |        | false ",
    "iast enabled, appsec enabled   | true  | true   | false ",
    "iast enabled, appsec disabled  | true  | false  | false ",
    "iast disabled, appsec unset    | false |        | false ",
    "iast disabled, appsec enabled  | false | true   | false ",
    "iast disabled, appsec disabled | false | false  | false "
  })
  void testOptOutModules(Boolean iast, Boolean appsec, boolean optOut)
      throws ReflectiveOperationException {
    // setup
    ClassLoader defaultAgentClassLoader = (ClassLoader) getAgentField("AGENT_CLASSLOADER");
    boolean defaultIastEnabled = (boolean) getAgentField("iastEnabled");
    boolean defaultIastFullyDisabled = (boolean) getAgentField("iastFullyDisabled");
    try {
      // and
      setAgentField("AGENT_CLASSLOADER", Thread.currentThread().getContextClassLoader());
      setSysConfig(IAST_ENABLED, iast);
      setSysConfig(APPSEC_ENABLED, appsec);
      boolean appSecEnabled = isAgentFeatureEnabled("APPSEC");
      boolean iastEnabled = isAgentFeatureEnabled("IAST");
      setAgentField("iastEnabled", iastEnabled);
      setAgentField("iastFullyDisabled", isIastFullyDisabled(appSecEnabled));
      // and
      clearIastModules();
      // when
      invokeAgentMethod("maybeStartIast", new Class<?>[] {Instrumentation.class}, (Object) null);
      // then
      for (Class<? extends IastModule> moduleType : getIastModules()) {
        IastModule module = getIastModule(moduleType);
        if (iastEnabled) {
          assertNotNull(module, "All modules should be started if IAST is enabled");
        } else if (optOut) {
          assertEquals(
              shouldBeOptOut(moduleType),
              module != null,
              "Only opt out modules should be enabled"
          );
        } else {
          assertNull(module, "No modules should be started if IAST is disabled");
        }
      }
    } finally {
      // cleanup
      setAgentField("AGENT_CLASSLOADER", defaultAgentClassLoader);
      setAgentField("iastEnabled", defaultIastEnabled);
      setAgentField("iastFullyDisabled", defaultIastFullyDisabled);
    }
  }

  private static void setSysConfig(String property, Boolean value) {
    if (value != null) {
      WithConfigExtension.injectSysConfig(property, value.toString());
    } else {
      WithConfigExtension.removeSysConfig(property);
    }
  }

  private static boolean shouldBeOptOut(Class<?> target) {
    return OPT_OUT_MODULES
      .stream()
      .anyMatch(optOutModule -> optOutModule.isAssignableFrom(target));
  }

  /**
   * The registered provider is only reachable through its private static field.
   */
  private static IastContext.Provider registeredContextProvider()
      throws ReflectiveOperationException {
    Field instance = IastContext.Provider.class.getDeclaredField("INSTANCE");
    instance.setAccessible(true);
    return (IastContext.Provider) instance.get(null);
  }

  // Agent keeps its IAST startup state and logic private: reach it through reflection
  private static Object getAgentField(String name) throws ReflectiveOperationException {
    Field field = Agent.class.getDeclaredField(name);
    field.setAccessible(true);
    return field.get(null);
  }

  private static void setAgentField(String name, Object value) throws ReflectiveOperationException {
    Field field = Agent.class.getDeclaredField(name);
    field.setAccessible(true);
    field.set(null, value);
  }

  private static boolean isAgentFeatureEnabled(String featureName)
      throws ReflectiveOperationException {
    Class<?> featureClass = Class.forName(Agent.class.getName() + "$AgentFeature");
    Field featureField = featureClass.getDeclaredField(featureName);
    featureField.setAccessible(true);
    return (boolean) invokeAgentMethod(
        "isFeatureEnabled",
        new Class<?>[] {featureClass},
        featureField.get(null)
    );
  }

  private static boolean isIastFullyDisabled(boolean appSecEnabled)
      throws ReflectiveOperationException {
    return (boolean) invokeAgentMethod(
        "isIastFullyDisabled",
        new Class<?>[] {boolean.class},
        appSecEnabled
    );
  }

  private static Object invokeAgentMethod(String name, Class<?>[] parameterTypes, Object... args)
      throws ReflectiveOperationException {
    Method method = Agent.class.getDeclaredMethod(name, parameterTypes);
    method.setAccessible(true);
    return method.invoke(null, args);
  }
}
