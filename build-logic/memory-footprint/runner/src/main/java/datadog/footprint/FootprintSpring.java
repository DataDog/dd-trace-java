package datadog.footprint;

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

final class FootprintSpring {
  static DispatcherServlet dispatcher(FootprintWorkload.Work work) {
    if (FootprintFixtures.present()) {
      Function<HttpServletRequest, Callable<String>> handle =
          request -> () -> Integer.toString(work.run(request));
      return FootprintFixtures.create(
          "SpringMvcFootprint", "dispatcher", new Class<?>[] {Function.class}, handle);
    }
    var context = new GenericWebApplicationContext();
    context.registerBean(FootprintWorkload.Work.class, () -> work);
    new AnnotatedBeanDefinitionReader(context).register(MvcConfiguration.class, Requests.class);
    return new DispatcherServlet(context);
  }

  @Configuration(proxyBeanMethods = false)
  @EnableWebMvc
  static class MvcConfiguration {}

  @RestController
  static class Requests {
    private final FootprintWorkload.Work work;

    Requests(FootprintWorkload.Work work) {
      this.work = work;
    }

    @GetMapping("/footprint/work")
    String handle(HttpServletRequest request) throws Exception {
      return Integer.toString(work.run(request));
    }
  }
}
