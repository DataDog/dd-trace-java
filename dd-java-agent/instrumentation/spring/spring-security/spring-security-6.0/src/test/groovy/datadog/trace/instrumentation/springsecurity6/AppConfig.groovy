package datadog.trace.instrumentation.springsecurity6

import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer

// Component scan defeats the purpose of configuring with specific classes
// excludeName works across Boot 3 (autoconfigure.web.servlet.error) and Boot 4 (webmvc.autoconfigure.error)
@SpringBootApplication(excludeName = [
  'org.springframework.boot.autoconfigure.web.servlet.error.ErrorMvcAutoConfiguration',
  'org.springframework.boot.webmvc.autoconfigure.error.ErrorMvcAutoConfiguration'
])
class AppConfig implements WebMvcConfigurer {
}
