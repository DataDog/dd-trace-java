package datadog.trace.instrumentation.gradle


import datadog.trace.api.civisibility.domain.BuildModuleLayout
import datadog.trace.api.civisibility.domain.SourceSet
import org.gradle.api.Project
import org.gradle.api.file.FileTree
import org.gradle.api.tasks.testing.Test
import org.slf4j.Logger
import org.slf4j.LoggerFactory

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

class AndroidGradleUtils {

  private static final Logger LOGGER = LoggerFactory.getLogger(AndroidGradleUtils)

  static BuildModuleLayout getAndroidModuleLayout(Project project, Test task) {
    try {
      def variant = getVariant(project, task)
      if (variant == null) {
        return null
      }

      LOGGER.debug("Found Android plugin variant: {} for task {}", variant.name, task.path)
      def sources = getSources(variant, project)
      def destinations = getDestinations(variant, project)
      return new BuildModuleLayout(Collections.singletonList(new SourceSet(SourceSet.Type.CODE, sources, destinations)))
    } catch (Exception e) {
      LOGGER.error("Could not get Android module layout for ${project.name} and ${task.path}", e)
      return null
    }
  }

  private static getVariant(Project project, Test task) {
    def androidPlugin = project.plugins.findPlugin('android')
      ?: project.plugins.findPlugin('android-library')
      ?: project.plugins.findPlugin('com.android.application')
      ?: project.plugins.findPlugin('com.android.library')

    LOGGER.debug("Found Android plugin: {}", androidPlugin.getClass().getName())
    def variants
    if (androidPlugin.class.simpleName == 'LibraryPlugin') {
      variants = project.android.libraryVariants
    } else {
      variants = project.android.applicationVariants
    }

    for (def v : variants) {
      if (task.path.endsWith("test${v.name.capitalize()}UnitTest") || task.path.endsWith("test${v.name.capitalize()}")) {
        return v
      }
    }
    return null
  }

  static Collection<File> getSources(variant) {
    return getSources(variant, null)
  }

  static Collection<File> getSources(variant, project) {
    Path buildDir = getBuildDir(project)
    def kotlinSourceSets = getKotlinSourceSets(project)
    Set<File> sources = new LinkedHashSet<>()
    for (def sourceSet : variant.sourceSets) {
      addCheckedInDirs(sources, getSrcDirs(sourceSet, 'java'), buildDir)
      addCheckedInDirs(sources, getSrcDirs(sourceSet, 'kotlin'), buildDir)
      if (kotlinSourceSets != null) {
        def sourceSetName = getPropertyValue(sourceSet, 'name')
        if (sourceSetName != null) {
          def kotlinSourceSet = findSourceSetByName(kotlinSourceSets, sourceSetName.toString())
          addCheckedInDirs(sources, getSrcDirs(kotlinSourceSet, 'kotlin'), buildDir)
        }
      }
    }
    return sources
  }

  private static Path getBuildDir(project) {
    if (project == null) {
      return null
    }
    try {
      def buildDir = getPropertyValue(project, 'buildDir')
      if (buildDir instanceof File) {
        return buildDir.toPath().toAbsolutePath().normalize()
      }
    } catch (Exception e) {
      LOGGER.debug("Could not read buildDir from project {}", project, e)
    }
    return null
  }

  private static getKotlinSourceSets(project) {
    if (project == null) {
      return null
    }
    try {
      def extensions = getPropertyValue(project, 'extensions')
      if (extensions == null) {
        return null
      }
      def kotlinExt = extensions.findByName('kotlin')
      return getPropertyValue(kotlinExt, 'sourceSets')
    } catch (Exception e) {
      LOGGER.debug("Could not read kotlin extension sourceSets from project {}", project, e)
      return null
    }
  }

  private static findSourceSetByName(sourceSets, String name) {
    try {
      if (sourceSets.metaClass.respondsTo(sourceSets, 'findByName', String)) {
        return sourceSets.findByName(name)
      }
    } catch (Exception e) {
      LOGGER.debug("Could not look up Kotlin sourceSet {}", name, e)
    }
    return null
  }

  private static Collection<File> getSrcDirs(obj, String propertyName) {
    if (obj == null) {
      return Collections.emptyList()
    }
    try {
      def dirSet = getPropertyValue(obj, propertyName)
      if (dirSet == null && obj.metaClass.respondsTo(obj, 'getExtensions')) {
        dirSet = obj.extensions?.findByName(propertyName)
      }
      def dirs = getPropertyValue(dirSet, 'srcDirs')
      if (dirs instanceof Collection) {
        return (Collection<File>) dirs
      }
    } catch (Exception e) {
      LOGGER.debug("Could not read {}.srcDirs from {}", propertyName, obj, e)
    }
    return Collections.emptyList()
  }

  private static getPropertyValue(obj, String propertyName) {
    if (obj == null) {
      return null
    }
    if (obj instanceof Map) {
      return obj.get(propertyName)
    }
    if (obj.hasProperty(propertyName)) {
      return obj."${propertyName}"
    }
    return null
  }

  private static void addCheckedInDirs(Set<File> target, Collection<File> dirs, Path buildDir) {
    if (dirs == null) {
      return
    }
    for (File dir : dirs) {
      if (dir == null) {
        continue
      }
      if (buildDir == null || !dir.toPath().toAbsolutePath().normalize().startsWith(buildDir)) {
        target.add(dir)
      }
    }
  }

  private static final EXCLUDES = [
    'android/databinding/**/*.class',
    '**/android/databinding/*Binding.class',
    '**/BR.*',
    '**/R.class',
    '**/R$*.class',
    '**/BuildConfig.*',
    '**/Manifest*.*',
    '**/*$ViewInjector*.*',
    '**/*$ViewBinder*.*',
    '**/*_MembersInjector.class',
    '**/Dagger*Component.class',
    '**/Dagger*Component$Builder.class',
    '**/*Module_*Factory.class'
  ]

  private static Collection<File> getDestinations(variant, Project project) {
    def javaDestinations = getJavaDestinations(variant)
    FileTree javaTree = project.fileTree(dir: javaDestinations, excludes: EXCLUDES)

    FileTree destinationsTree
    def kotlinDestinations = "${project.buildDir}/tmp/kotlin-classes/${variant.name}"
    if (Files.exists(Paths.get(kotlinDestinations))) {
      def kotlinTree = project.fileTree(dir: kotlinDestinations, excludes: EXCLUDES)
      destinationsTree = javaTree + kotlinTree
    } else {
      destinationsTree = javaTree
    }

    LOGGER.debug("Using destination tree: {}", destinationsTree.files)
    return destinationsTree.files
  }

  private static getJavaDestinations(variant) {
    def javaCompileTask
    if (variant.hasProperty('javaCompileProvider')) {
      javaCompileTask = variant.javaCompileProvider.get()
    } else {
      javaCompileTask = variant.javaCompile
    }
    if (javaCompileTask.hasProperty('destinationDirectory')) {
      return javaCompileTask.destinationDirectory.asFile.get()
    }
    return javaCompileTask.destinationDir
  }
}
