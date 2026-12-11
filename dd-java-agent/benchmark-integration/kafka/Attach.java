import com.sun.tools.attach.VirtualMachine;

/**
 * Loads a Java agent into a running JVM: {@code java Attach.java <pid> <agent.jar>}.
 *
 * <p>The late-attach benchmark uses it to attach the tracer to an already-warm consumer.
 */
public class Attach {
  public static void main(String[] args) throws Exception {
    VirtualMachine vm = VirtualMachine.attach(args[0]);
    try {
      vm.loadAgent(args[1]);
    } finally {
      vm.detach();
    }
  }

  private Attach() {}
}
