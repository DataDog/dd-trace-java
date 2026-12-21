package datadog.smoke;

public class Shared {
  public static String hello() {
    return "B";
  }

  public static int extra(int x) {
    if (x > 0) {
      return 1;
    }
    return 2;
  }
}
