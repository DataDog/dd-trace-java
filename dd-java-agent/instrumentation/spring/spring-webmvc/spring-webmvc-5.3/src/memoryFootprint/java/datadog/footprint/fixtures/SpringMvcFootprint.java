package datadog.footprint.fixtures;

import java.util.concurrent.Callable;
import java.util.function.Function;
import javax.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.AnnotatedBeanDefinitionReader;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.support.GenericWebApplicationContext;
import org.springframework.web.servlet.DispatcherServlet;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

public final class SpringMvcFootprint {
  public static DispatcherServlet dispatcher(Function<HttpServletRequest, Callable<String>> work) {
    GenericWebApplicationContext context = new GenericWebApplicationContext();
    context.registerBean(Requests.class, () -> new Requests(work));
    new AnnotatedBeanDefinitionReader(context).register(MvcConfiguration.class);
    return new DispatcherServlet(context);
  }

  @Configuration(proxyBeanMethods = false)
  @EnableWebMvc
  static class MvcConfiguration {}

  @RestController
  static class Requests {
    private final Function<HttpServletRequest, Callable<String>> work;

    Requests(Function<HttpServletRequest, Callable<String>> work) {
      this.work = work;
    }

    @GetMapping("/footprint/work")
    String handle(HttpServletRequest request) throws Exception {
      return work.apply(request).call();
    }
  }
}
