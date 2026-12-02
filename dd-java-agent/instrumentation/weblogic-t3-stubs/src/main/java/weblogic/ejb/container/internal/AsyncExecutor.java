package weblogic.ejb.container.internal;

import java.util.concurrent.Future;

/** Runs an EJB {@code @Asynchronous} invocation on a WebLogic work manager thread. */
public abstract class AsyncExecutor<V> implements Runnable, Future<V> {}
