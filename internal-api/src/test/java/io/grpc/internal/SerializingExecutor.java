package io.grpc.internal;

/** Stands in for grpc-java's call executor drain, which internal-api tests do not depend on. */
public final class SerializingExecutor implements Runnable {
  @Override
  public void run() {}
}
