package org.example;

import static org.testng.Assert.fail;

import org.testng.annotations.DataProvider;
import org.testng.annotations.Factory;
import org.testng.annotations.Test;

public class TestFactoryEfd {

  private final String label;
  private int attempts;

  @Factory(dataProvider = "instances")
  public TestFactoryEfd(String label) {
    this.label = label;
  }

  @DataProvider
  public static Object[][] instances() {
    return new Object[][] {{"first"}, {"second"}};
  }

  @Test
  public void test_factory_efd() {
    if (++attempts == 1) {
      fail("first attempt failed for " + label);
    }
  }
}
