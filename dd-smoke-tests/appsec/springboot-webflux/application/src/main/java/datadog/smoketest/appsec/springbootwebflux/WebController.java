package datadog.smoketest.appsec.springbootwebflux;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/**
 * Annotated endpoints for the AppSec smoke test. No mapping may match {@code /nfd-probe/**}: that
 * path must fall through to the framework's own 404.
 */
@RestController
public class WebController {
  @GetMapping("/hello")
  public Mono<String> hello() {
    return Mono.just("OK");
  }

  /**
   * Returns the requested status code so a response-status blocking rule can match it.
   */
  @GetMapping("/status")
  public Mono<ResponseEntity<String>> status(@RequestParam("code") int code) {
    return Mono.just(ResponseEntity.status(code).body("status " + code));
  }
}
