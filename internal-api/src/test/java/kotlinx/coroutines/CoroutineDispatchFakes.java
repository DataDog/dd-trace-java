package kotlinx.coroutines;

// Stand-ins for the dispatcher classes whose type names LogicalTasks matches; only their names
// matter, and the tests reach them by name since they are package-private.

final class DispatchedContinuation {}

final class CancellableContinuationImpl {}

final class LimitedDispatcher {
  static final class Worker {}
}

final class Unrelated {}
