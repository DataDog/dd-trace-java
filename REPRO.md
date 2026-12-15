# Repro: Jakarta Servlet 5 creates no `servlet.request` span (WebLogic 15)

Local reproduction branch for APMS-21142, APMS-21102 and APMS-21150, discussed in Slack #apm-integrations
(https://dd.slack.com/archives/C03T3KLALHF/p1796166563490649).
On Oracle WebLogic 15 (Jakarta Servlet 5, `jakarta.servlet`), dd-trace-java reports no `servlet.request` server span.
AppSec, which needs the server span, stops working too.
No fix is included here.

## Root cause

Confirmed in code.
The Jakarta Servlet 5 integration only decorates a server span that another instrumentation already created.
It never creates one itself.

- `dd-java-agent/instrumentation/servlet/jakarta-servlet-5.0/src/main/java/datadog/trace/instrumentation/servlet5/JakartaServletInstrumentation.java:58-76`:
  `JakartaServletAdvice.before` reads `DD_CONTEXT_ATTRIBUTE` from the request.
  If a span is present, it enriches it and returns it; otherwise it returns `null`.
  There is no `extract`/`startSpan` call anywhere in the advice.
- `JakartaServletInstrumentation.java:79-91`: on exit it only sets `user.principal` on that existing span.
- Compare with the javax `dd-java-agent/instrumentation/servlet/javax-servlet/javax-servlet-3.0/src/main/java/datadog/trace/instrumentation/servlet3/Servlet3Advice.java`:
  lines 89-98 reuse an existing span the same way, but lines 100-108 fall back to
  `DECORATE.extract(...)`, `DECORATE.startSpan(...)`, `onRequest(...)` and store the context in `DD_CONTEXT_ATTRIBUTE`.
  Lines 114-120 apply AppSec request blocking, and lines 152-210 finish the span, including async handling.
  `Servlet3Instrumentation.java:42-58` applies this to `service`/`doFilter` of every `javax.servlet.http.HttpServlet` subclass and `FilterChain`.
- Only server-level instrumentations put a span into `datadog.context` (`HttpServerDecorator.DD_CONTEXT_ATTRIBUTE`, `agent-bootstrap/.../HttpServerDecorator.java:66`):
  tomcat, jetty, undertow, liberty, grizzly, netty and a few others.
  No WebLogic instrumentation exists (`grep -ril weblogic dd-java-agent/instrumentation` finds only unrelated JMS/HTTP client references).

Result: on older WebLogic (javax), `Servlet3Advice` created the span.
On WebLogic 15 (jakarta), nothing creates it.
The jakarta module even reuses Servlet 3 classes through a `javax`→`jakarta` relocation (`jakarta-servlet-5.0/build.gradle`, `relocatedJavaxJar`), but only the IAST/body-wrapper classes, not `Servlet3Advice`.

## Reproduction

| Test | Container | Server instrumentation | Expected | Today |
|---|---|---|---|---|
| `jakarta-servlet-5.0`: `JakartaServletNoServerInstrumentationTest` | embedded Tomcat 10.0.8 (Jakarta Servlet 5) | none on the test classpath | one `servlet.request` span, component `java-web-servlet` | **FAILS**: no trace at all |
| `javax-servlet-3.0`: `Servlet3NoServerInstrumentationControlTest` (control) | embedded Tomcat 8.0.41 (javax Servlet 3.1) | disabled (`integration.tomcat.enabled=false`) | same | passes, span created by `Servlet3Advice` |

Both tests start an embedded Tomcat, serve a plain `HttpServlet` on `/hello` and send `GET /hello` over a raw socket, so no HTTP client span is created.
The control checks `component=java-web-servlet` (not `tomcat-server`) to prove the Servlet 3 advice, not Tomcat, made the span.

### Run

Gradle needs JDK 21 to run (here a user-local Temurin 21 in `~/.jdks`):

```shell
export JAVA_HOME=~/.jdks/jdk-21.0.13.1+2/Contents/Home
./gradlew \
  :dd-java-agent:instrumentation:servlet:jakarta-servlet-5.0:test --tests '*JakartaServletNoServerInstrumentationTest' \
  :dd-java-agent:instrumentation:servlet:javax-servlet:javax-servlet-3.0:test --tests '*Servlet3NoServerInstrumentationControlTest' \
  --continue
```

### Observed (2026-12-15)

```
> Task :dd-java-agent:instrumentation:servlet:javax-servlet:javax-servlet-3.0:test        (1 test, 0 failures)

> Task :dd-java-agent:instrumentation:servlet:jakarta-servlet-5.0:test

JakartaServletNoServerInstrumentationTest > jakartaServletCreatesServerSpanWithoutServerInstrumentation() FAILED
    org.opentest4j.AssertionFailedError at JakartaServletNoServerInstrumentationTest.java:104

org.opentest4j.AssertionFailedError: No trace reported for GET /hello: expected one 'servlet.request'
server span (component java-web-servlet) created by the servlet instrumentation, got traces=ListWriter { size=0 }

1 test completed, 1 failed
```

The HTTP response is `200` (asserted before the span check), so the servlet ran; it just produced no trace.

### Expected

One trace with a root `servlet.request` span, `component=java-web-servlet`, as the javax control gets.

## Why the proxy is faithful to WebLogic 15

- What matters is which dd-trace-java instrumentations fire, not the container brand.
  On WebLogic 15, no server-level instrumentation matches `weblogic.*` classes, so nothing sets `datadog.context` before the servlet runs.
  In the jakarta test, the instrumentation projects on `testRuntimeClasspath` are `jakarta-servlet-5.0` itself, `iast-instrumenter`, `java-concurrent-1.8` and `java-lang-classloading-1.8` (checked with `dependencies --configuration testRuntimeClasspath`).
  None of them creates server spans, and the Tomcat integration is not a test dependency.
  So the request reaches `HttpServlet.service(ServletRequest, ServletResponse)` with no span, exactly as on WebLogic 15.
- The servlet is a plain `jakarta.servlet.http.HttpServlet` subclass, the type `JakartaServletInstrumentation` matches (`hierarchyMarkerType` `jakarta.servlet.http.HttpServlet`).
- The control is the same setup on javax with the server integration disabled, which matches older WebLogic plus `Servlet3Advice`.

## What the proxy does not cover

- WebLogic's own classes: its `FilterChain` implementation, request/response wrappers, `ServletStubImpl` dispatch, work managers and threading.
  If WebLogic calls `service` through a path the matcher misses (for example a servlet not extending `HttpServlet`), a fix in the Jakarta advice alone might not be enough.
- Async servlets, forwards/includes and error dispatches.
- AppSec/IAST end-to-end behaviour (blocking, request body), only inferred from the missing span.
- WebLogic 15 is Jakarta EE 9.1 (Servlet 5.0); Servlet 6 containers take the same code path but were not run here.
- JDK: the tests ran on the default test JVM of the Gradle build, not on the JDKs customers run WebLogic 15 with.

## Fix sketch (not implemented)

Mirror the Servlet 3 fallback in the Jakarta Servlet 5 integration:

1. Add a `Servlet5Decorator` (jakarta twin of `Servlet3Decorator`), with component `java-web-servlet` and instrumentation names `servlet`, `servlet-5`.
   Possibly obtain it through the existing `javax`→`jakarta` relocation of the `javax-servlet-3.0` classes.
2. In `JakartaServletAdvice.before`, when `DD_CONTEXT_ATTRIBUTE` holds no span (and no dispatch span is set):
   `extract` → `startSpan` → `context.attach()` → `afterStart`/`onRequest`.
   Then set `DD_CONTEXT_ATTRIBUTE` and the correlation IDs on the request, and apply `getRequestBlockingAction()` with `JakartaServletBlockingHelper` (skip the method body when blocked).
3. In `after`: `onResponse`/`onError`, then `beforeFinish` and finish only when this advice created the span.
   Hand off to an async listener when `isAsyncStarted()`, as `Servlet3Advice` lines 162-182 do.
4. Consider matching `FilterChain.doFilter` as well, like `Servlet3Instrumentation`, so the span starts before filters.
5. Keep existing server integrations (Tomcat 10+, Jetty 11+, Undertow, Liberty) unchanged: they set the context first, so the fallback stays inert there.
   Their existing HttpServerTest suites would catch double spans.

Once that lands, `JakartaServletNoServerInstrumentationTest` should pass unchanged.
