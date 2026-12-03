val api by configurations.dependencyScope("api")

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

dependencies {
  add(api.name, project(":internal-api:internal-api-common"))
  add(api.name, project(":internal-api:internal-api-8"))
}
