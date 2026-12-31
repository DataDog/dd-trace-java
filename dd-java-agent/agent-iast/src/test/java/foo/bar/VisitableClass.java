package foo.bar;

/**
 * Simple bean used to exercise object visiting outside of well known packages.
 */
public class VisitableClass {
  private String name;
  private VisitableClass cycle;

  public String getName() {
    return name;
  }

  public void setName(String name) {
    this.name = name;
  }

  public VisitableClass getCycle() {
    return cycle;
  }

  public void setCycle(VisitableClass cycle) {
    this.cycle = cycle;
  }
}
