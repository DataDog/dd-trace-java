val api by configurations.dependencyScope("api")
val testFixturesApi by configurations.dependencyScope("testFixturesApi")

configurations.consumable("apiElements") {
  extendsFrom(api)
  attributes {
    attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_API))
  }
}

configurations.consumable("runtimeElements") {
  extendsFrom(api)
  attributes {
    attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
    attribute(Usage.USAGE_ATTRIBUTE, objects.named(Usage.JAVA_RUNTIME))
  }
}

val testFixturesCapability = "$group:$name-test-fixtures:$version"
for ((variant, usage) in mapOf(
  "testFixturesApiElements" to Usage.JAVA_API,
  "testFixturesRuntimeElements" to Usage.JAVA_RUNTIME,
)) {
  configurations.consumable(variant) {
    extendsFrom(api, testFixturesApi)
    attributes {
      attribute(Category.CATEGORY_ATTRIBUTE, objects.named(Category.LIBRARY))
      attribute(Usage.USAGE_ATTRIBUTE, objects.named(usage))
    }
    outgoing.capability(testFixturesCapability)
  }
}

dependencies {
  add(api.name, project(":internal-api:internal-api-common"))
  add(api.name, project(":internal-api:internal-api-8"))
  add(testFixturesApi.name, testFixtures(project(":internal-api:internal-api-common")))
}
