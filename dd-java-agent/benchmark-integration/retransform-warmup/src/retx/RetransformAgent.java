package retx;

import java.lang.instrument.Instrumentation;
import java.util.ArrayList;
import java.util.List;

/**
 * Control arm: after a delay, retransforms already-loaded classes whose names start with the
 * given prefixes, without registering any transformer. The new class bytes are identical to the
 * old ones, so any slowdown comes from the JVM discarding compiled code, not from new code.
 *
 * <p>Agent args: DELAY_SECONDS;PREFIX[,PREFIX...][;each]. By default all classes are
 * retransformed in one call, as the tracer does; {@code each} retransforms them one call at a time.
 */
public final class RetransformAgent {
  public static void premain(String args, Instrumentation inst) {
    String[] parts = args.split(";");
    long delaySeconds = Long.parseLong(parts[0]);
    String[] prefixes = parts[1].split(",");
    Thread t =
        new Thread(
            () -> {
              try {
                Thread.sleep(delaySeconds * 1000);
              } catch (InterruptedException e) {
                return;
              }
              List<Class<?>> targets = new ArrayList<>();
              for (Class<?> c : inst.getAllLoadedClasses()) {
                String n = c.getName();
                if (!inst.isModifiableClass(c) || n.indexOf('/') >= 0) continue;
                for (String p : prefixes) {
                  if (n.startsWith(p)) {
                    targets.add(c);
                    break;
                  }
                }
              }
              long before = System.nanoTime();
              int ok = 0;
              if (parts.length < 3 || !parts[2].equals("each")) {
                try {
                  inst.retransformClasses(targets.toArray(new Class<?>[0]));
                  ok = targets.size();
                } catch (Throwable e) {
                  System.err.println("[retx] batch retransform failed: " + e);
                }
                targets.clear();
              }
              for (Class<?> c : targets) {
                try {
                  inst.retransformClasses(c);
                  ok++;
                } catch (Throwable e) {
                  // skip classes the JVM refuses
                }
              }
              System.err.printf(
                  "[retx] retransformed %d classes in %.1f ms%n",
                  ok, (System.nanoTime() - before) / 1e6);
            },
            "retx-trigger");
    t.setDaemon(true);
    t.start();
  }
}
