package datadog.smoke;

public class WhiteboxProbe {
  public WhiteboxProbe() {}

  public static int addTwo(int a) {
    return Calculator.add(a, 2);
  }
}
