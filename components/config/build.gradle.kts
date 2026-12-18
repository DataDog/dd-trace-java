plugins {
  `java-library`
  id("dd-trace-java.module.bootstrap-component")
}

description = "Configuration sources, origins and reporting interfaces"

dependencies {
  implementation(project(":components:environment"))
  compileOnly(libs.jsr305)
}
