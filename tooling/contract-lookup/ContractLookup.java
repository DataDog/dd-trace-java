import com.sun.source.tree.AnnotationTree;
import com.sun.source.tree.ArrayTypeTree;
import com.sun.source.tree.ClassTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.ParameterizedTypeTree;
import com.sun.source.tree.Tree;
import com.sun.source.tree.VariableTree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.SourcePositions;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import com.sun.source.util.Trees;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;

/**
 * Lists the code a change makes that uses the performance-contract annotations.
 *
 * <p>The perf-review skill's contract checks (#8-#10) fire on code that never names the annotation:
 * a field of a type marked {@code @NoEscape}, a call into a class marked {@code @BackgroundOnly}.
 * This prints three lists for the reviewer to check against {@code
 * .agents/skills/perf-review/references/checks/contracts.md}:
 *
 * <ol>
 *   <li>Marked elements: each contract annotation and the type, field or method it marks, plus the
 *       types {@code @ImpliedFor} lists on {@code StaticLifetime} and their subtypes.
 *   <li>One hop: class-level fields and methods declared with a marked type.
 *   <li>Lines that use either list: the diff's added lines, or every line of {@code --paths}. In
 *       those files a call through a local or parameter of a marked type ({@code
 *       cache.getUtf8(...)}) counts too. A file whose diff removes a contract annotation or a
 *       {@code @SuppressPerfContract} exemption (direct or through a named annotation) is scanned
 *       in full, since its existing lines may now fall under a check. Effects on other files, such
 *       as callers of a method that lost {@code @ForegroundSafe}, are not followed.
 * </ol>
 *
 * <p>Declarations are read from javac syntax trees ({@link JavacTask#parse}), which needs no
 * classpath, so annotations, fields and supertypes are found however they are laid out across
 * lines. Uses in list 3 are still matched by name: a hit is a place to look, not a finding. Git
 * selects the snapshot and the diff; by default the lookup reads the working tree, including
 * uncommitted edits, as the review does.
 *
 * <p>Usage, from anywhere in the repository. The {@code contract-lookup} script finds a JDK 17 or
 * later; {@code java ContractLookup.java} works too when {@code java} is new enough.
 *
 * <pre>
 * tooling/contract-lookup/contract-lookup [--diff-base SHA] [--rev REV] [--paths FILE ...]
 * </pre>
 */
public final class ContractLookup {
  static final Set<String> ANNOTATIONS =
      Set.of(
          "NoEscape",
          "StaticLifetime",
          "ImpliedFor",
          "Singleton",
          "BackgroundOnly",
          "ForegroundSafe");

  /**
   * The exemption annotation, in {@code datadog.contract}, and the annotations it meta-annotates.
   */
  static final String SUPPRESS = "SuppressPerfContract";

  static final List<String> PACKAGES = List.of("datadog.contract", "datadog.trace.api.function");
  // any module's main sources: the annotations live in components/annotations, and lived in
  // internal-api before the toolbox split, so older revisions still work
  static final List<String> ANNOTATION_DIRS =
      PACKAGES.stream()
          .map(p -> ":(glob)**/src/main/java/" + p.replace('.', '/') + "/*.java")
          .toList();
  // test source sets only (src/test, src/latestDepTest, src/testFixtures, ...), not a production
  // package that happens to be named test; tooling/ is excluded so this tool's own test fixtures
  // don't count as main code
  // (glob: unlike a plain pathspec's, * stays within one path segment)
  static final List<String> MAIN =
      List.of(
          "*.java",
          ":(exclude,glob)**/src/*[Tt]est/**",
          ":(exclude,glob)**/src/*[Tt]est_*/**",
          ":(exclude,glob)**/src/testFixtures/**",
          ":(exclude,glob)**/src/jmh/**",
          ":(exclude)tooling/*");

  private static final String ANNOTATION_NAMES = String.join("|", new TreeSet<>(ANNOTATIONS));
  private static final String PKG =
      PACKAGES.stream().map(p -> p.replace(".", "\\.")).collect(Collectors.joining("|", "(", ")"));
  private static final Pattern COMMENT_LINE = Pattern.compile("^\\s*(\\*|//|/\\*)");

  private ContractLookup() {}

  /** An annotated element, or a type that {@code @ImpliedFor} names. */
  record Marked(String kind, String name, String annotation, String location) {
    @Override
    public String toString() {
      return kind + " " + name + " " + annotation + " " + location;
    }
  }

  /** A line the lookup reports on: an added line, or a line of a file scanned in full. */
  record Line(String path, int number, String text) {}

  /** Reads Java source and Git history from the working tree, or from a commit when rev is set. */
  static final class Source {
    final Path top;
    final String rev;

    Source(Path top, String rev) {
      this.top = top;
      this.rev = rev;
    }

    /** {@code git grep -l -E} over the snapshot: the paths with a line matching pattern. */
    List<String> grepFiles(String pattern, List<String> pathspecs) {
      List<String> cmd =
          // --no-color: a user's color.grep=always would put escapes in the file names
          new ArrayList<>(
              List.of("git", "grep", "--no-color", "-I", "-z", "-l", "-E", "-e", pattern));
      if (rev != null) {
        cmd.add(rev);
      }
      cmd.add("--");
      cmd.addAll(pathspecs);
      Result result = run(cmd);
      if (result.code == 1) {
        return List.of();
      }
      if (result.code != 0) {
        throw new LookupException("git grep failed: " + result.err.strip());
      }
      String prefix = rev != null ? rev + ":" : "";
      List<String> paths = new ArrayList<>();
      for (String path : result.out.split("\0")) {
        if (!path.isEmpty()) {
          paths.add(path.substring(prefix.length()));
        }
      }
      return paths;
    }

    String read(String path) {
      if (rev != null) {
        Result result = run(List.of("git", "show", rev + ":" + path));
        return result.code == 0 ? result.out : "";
      }
      try {
        // a symlink must not lead the lookup to read files outside the checkout
        Path file = top.resolve(path).toRealPath();
        if (!file.startsWith(top.toRealPath())) {
          return "";
        }
        return new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
      } catch (IOException e) {
        return "";
      }
    }

    String diff(String base, boolean namesOnly) {
      // pin the output format: a user's diff.noprefix, color or external diff would change the
      // "+++ b/" headers the diff parsing relies on
      List<String> cmd =
          new ArrayList<>(
              List.of(
                  "git",
                  "diff",
                  "--no-color",
                  "--no-ext-diff",
                  "--src-prefix=a/",
                  "--dst-prefix=b/",
                  // a user's diff.interHunkContext would merge hunks and insert context lines
                  "--inter-hunk-context=0",
                  namesOnly ? "--name-only" : "-U0",
                  base));
      if (rev != null) {
        cmd.add(rev);
      }
      cmd.add("--");
      cmd.addAll(MAIN);
      Result result = run(cmd);
      if (result.code != 0) {
        throw new LookupException("git diff failed: " + result.err.strip());
      }
      return result.out;
    }

    Result run(List<String> cmd) {
      return ContractLookup.run(top, cmd);
    }
  }

  record Result(int code, String out, String err) {}

  static final class LookupException extends RuntimeException {
    LookupException(String message) {
      super(message);
    }
  }

  static Result run(Path dir, List<String> cmd) {
    try {
      Path err = Files.createTempFile("contract-lookup", ".err");
      try {
        Process process =
            new ProcessBuilder(cmd).directory(dir.toFile()).redirectError(err.toFile()).start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = process.waitFor();
        return new Result(code, out, Files.readString(err));
      } finally {
        Files.deleteIfExists(err);
      }
    } catch (IOException e) {
      throw new LookupException("could not run " + cmd.get(0) + ": " + e.getMessage());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new LookupException("interrupted running " + cmd.get(0));
    }
  }

  /** A parsed file and the positions javac recorded for it. */
  record Parsed(String path, CompilationUnitTree unit, SourcePositions positions) {
    long line(Tree tree) {
      return unit.getLineMap().getLineNumber(positions.getStartPosition(unit, tree));
    }
  }

  /**
   * Parses paths without resolving types, so no classpath is needed. Unreadable files are skipped.
   */
  static List<Parsed> parse(Source source, Collection<String> paths) {
    Map<URI, String> pathOf = new LinkedHashMap<>();
    List<JavaFileObject> files = new ArrayList<>();
    for (String path : new TreeSet<>(paths)) {
      String text = source.read(path);
      if (text.isEmpty()) {
        continue;
      }
      URI uri = URI.create("string:///" + path.replace(" ", "%20"));
      pathOf.put(uri, path);
      files.add(
          new SimpleJavaFileObject(uri, JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
              return text;
            }
          });
    }
    if (files.isEmpty()) {
      return List.of();
    }
    JavacTask task =
        (JavacTask)
            ToolProvider.getSystemJavaCompiler()
                .getTask(null, null, diagnostic -> {}, List.of("-proc:none"), null, files);
    SourcePositions positions = Trees.instance(task).getSourcePositions();
    List<Parsed> parsed = new ArrayList<>();
    try {
      for (CompilationUnitTree unit : task.parse()) {
        parsed.add(new Parsed(pathOf.get(unit.getSourceFile().toUri()), unit, positions));
      }
    } catch (IOException e) {
      throw new LookupException("could not parse: " + e.getMessage());
    }
    return parsed;
  }

  /**
   * The simple name a type tree refers to: {@code Cache} for {@code lib.Cache<T>[]}, or "" for a
   * primitive, {@code var} or wildcard, which no set of type names contains.
   */
  static String simpleName(Tree type) {
    while (true) {
      if (type instanceof ParameterizedTypeTree parameterized) {
        type = parameterized.getType();
      } else if (type instanceof ArrayTypeTree array) {
        type = array.getType();
      } else if (type instanceof MemberSelectTree select) {
        return select.getIdentifier().toString();
      } else if (type instanceof IdentifierTree identifier) {
        return identifier.getName().toString();
      } else {
        return "";
      }
    }
  }

  /** The contract annotation this is, or null: a listed simple name, unqualified or in PACKAGES. */
  static String contractName(AnnotationTree annotation) {
    String written = annotation.getAnnotationType().toString();
    int dot = written.lastIndexOf('.');
    String name = written.substring(dot + 1);
    if (!ANNOTATIONS.contains(name)) {
      return null;
    }
    return dot < 0 || PACKAGES.contains(written.substring(0, dot)) ? name : null;
  }

  /** List 1, in path and line order. */
  static List<Marked> findMarked(Source source) {
    Set<String> files = new TreeSet<>();
    files.addAll(
        source.grepFiles(
            "import "
                + PKG
                + "\\.("
                + ANNOTATION_NAMES
                + ");|@"
                + PKG
                + "\\.("
                + ANNOTATION_NAMES
                + ")",
            MAIN));
    files.addAll(source.grepFiles("@(" + ANNOTATION_NAMES + ")([[:space:](]|$)", ANNOTATION_DIRS));
    List<Marked> marked = new ArrayList<>();
    for (Parsed file : parse(source, files)) {
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitClass(ClassTree tree, Void unused) {
          mark(tree.getModifiers().getAnnotations(), "type", tree.getSimpleName().toString());
          return super.visitClass(tree, unused);
        }

        @Override
        public Void visitVariable(VariableTree tree, Void unused) {
          mark(tree.getModifiers().getAnnotations(), "field", tree.getName().toString());
          return super.visitVariable(tree, unused);
        }

        @Override
        public Void visitMethod(MethodTree tree, Void unused) {
          mark(tree.getModifiers().getAnnotations(), "method", tree.getName().toString());
          return super.visitMethod(tree, unused);
        }

        private void mark(List<? extends AnnotationTree> annotations, String kind, String name) {
          for (AnnotationTree annotation : annotations) {
            String contract = contractName(annotation);
            if (contract == null) {
              continue;
            }
            String location = file.path() + ":" + file.line(annotation);
            if (contract.equals("ImpliedFor")) {
              for (String implied : classLiterals(annotation)) {
                marked.add(new Marked("implied", implied, "@ImpliedFor", location));
              }
            } else {
              marked.add(new Marked(kind, name, "@" + contract, location));
            }
          }
        }
      }.scan(file.unit(), null);
    }
    return marked;
  }

  /** The X in each {@code X.class} an annotation's arguments name. */
  static List<String> classLiterals(AnnotationTree annotation) {
    List<String> names = new ArrayList<>();
    for (Tree argument : annotation.getArguments()) {
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitMemberSelect(MemberSelectTree tree, Void unused) {
          if (tree.getIdentifier().contentEquals("class")) {
            String name = simpleName(tree.getExpression());
            if (!name.isEmpty()) {
              names.add(name);
            }
            return null;
          }
          return super.visitMemberSelect(tree, unused);
        }
      }.scan(argument, null);
    }
    return names;
  }

  /** Every type that extends or implements one of roots, at any depth, in discovery order. */
  static List<String> findSubtypes(Source source, Collection<String> roots) {
    Set<String> known = new LinkedHashSet<>(roots);
    Set<String> frontier = new TreeSet<>(roots);
    List<String> found = new ArrayList<>();
    while (!frontier.isEmpty()) {
      Set<String> parents = frontier;
      Set<String> next = new TreeSet<>();
      for (Parsed file : parse(source, source.grepFiles(words(parents), MAIN))) {
        new TreeScanner<Void, Void>() {
          @Override
          public Void visitClass(ClassTree tree, Void unused) {
            List<Tree> supertypes = new ArrayList<>(tree.getImplementsClause());
            if (tree.getExtendsClause() != null) {
              supertypes.add(tree.getExtendsClause());
            }
            for (Tree supertype : supertypes) {
              if (parents.contains(simpleName(supertype))) {
                next.add(tree.getSimpleName().toString());
              }
            }
            return super.visitClass(tree, unused);
          }
        }.scan(file.unit(), null);
      }
      next.removeAll(known);
      known.addAll(next);
      found.addAll(next);
      frontier = next;
    }
    return found;
  }

  /**
   * List 2: class-level fields of a marked type, and Declarer.name of methods returning one, the
   * declarer being the method's own (possibly nested) class.
   */
  static void findHolders(
      Source source, Set<String> types, Set<String> fields, Set<String> methods) {
    for (Parsed file : parse(source, source.grepFiles(words(types), MAIN))) {
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitClass(ClassTree tree, Void unused) {
          String declarer = tree.getSimpleName().toString();
          for (Tree member : tree.getMembers()) {
            if (member instanceof VariableTree field
                && types.contains(simpleName(field.getType()))) {
              fields.add(field.getName().toString());
            } else if (member instanceof MethodTree method
                && method.getReturnType() != null
                && types.contains(simpleName(method.getReturnType()))) {
              methods.add(declarer + "." + method.getName());
            }
          }
          return super.visitClass(tree, unused);
        }
      }.scan(file.unit(), null);
    }
  }

  /** {path: names} of locals and parameters declared with a marked type in each file. */
  static Map<String, Set<String>> findLocals(
      Source source, Collection<String> paths, Set<String> types) {
    Map<String, Set<String>> found = new LinkedHashMap<>();
    for (Parsed file : parse(source, paths)) {
      Set<String> names = new TreeSet<>();
      new TreePathScanner<Void, Void>() {
        @Override
        public Void visitVariable(VariableTree tree, Void unused) {
          boolean field = getCurrentPath().getParentPath().getLeaf() instanceof ClassTree;
          if (!field && types.contains(simpleName(tree.getType()))) {
            names.add(tree.getName().toString());
          }
          return super.visitVariable(tree, unused);
        }
      }.scan(file.unit(), null);
      if (!names.isEmpty()) {
        found.put(file.path(), names);
      }
    }
    return found;
  }

  /**
   * The named annotations meta-annotated {@code @SuppressPerfContract}: exemptions by another name.
   */
  static Set<String> findNamedSuppressions(Source source) {
    Set<String> names = new TreeSet<>();
    for (Parsed file : parse(source, source.grepFiles(SUPPRESS, MAIN))) {
      new TreeScanner<Void, Void>() {
        @Override
        public Void visitClass(ClassTree tree, Void unused) {
          if (tree.getKind() == Tree.Kind.ANNOTATION_TYPE) {
            for (AnnotationTree annotation : tree.getModifiers().getAnnotations()) {
              if (simpleName(annotation.getAnnotationType()).equals(SUPPRESS)) {
                names.add(tree.getSimpleName().toString());
              }
            }
          }
          return super.visitClass(tree, unused);
        }
      }.scan(file.unit(), null);
    }
    return names;
  }

  /**
   * The lines list 3 checks: every line of paths; or each added line of the diff, and every line of
   * a file whose diff adds or removes a contract annotation or a suppression, or edits a contract
   * named in a suppression's value. Adding an annotation above an unchanged declaration puts that
   * declaration under a check, and removing one takes away an exemption, so the whole file is
   * scanned in both cases.
   */
  static List<Line> linesToCheck(Source source, String base, List<String> paths) {
    List<Line> lines = new ArrayList<>();
    if (paths != null && !paths.isEmpty()) {
      for (String path : paths) {
        lines.addAll(allLines(source, path));
      }
      return lines;
    }
    Set<String> triggers = new TreeSet<>(ANNOTATIONS);
    triggers.add(SUPPRESS);
    triggers.addAll(findNamedSuppressions(source));
    // a named suppression deleted along with its last use only exists in the base
    triggers.addAll(findNamedSuppressions(new Source(source.top, base)));
    // an annotation, or a contract named as a suppression's value (ForegroundSafe.class), which can
    // sit on its own line inside a multi-line value array
    Pattern trigger =
        Pattern.compile(
            "@(?:[\\w.]+\\.)?("
                + alternation(triggers)
                + ")\\b|\\b("
                + alternation(triggers)
                + ")\\.class\\b");
    Map<String, List<Line>> added = new LinkedHashMap<>();
    Set<String> rescanned = new LinkedHashSet<>();
    String path = null;
    int number = 0;
    for (String line : source.diff(base, false).split("\n", -1)) {
      if (line.startsWith("+++ ")) {
        path = line.startsWith("+++ b/") ? line.substring(6) : null;
        if (path != null) {
          added.putIfAbsent(path, new ArrayList<>());
        }
      } else if (line.startsWith("--- ")) {
        continue;
      } else if (line.startsWith("@@")) {
        String[] range = line.split(" ")[2].substring(1).split(",");
        number = Integer.parseInt(range[0]);
      } else if (line.startsWith("+") && path != null) {
        added.get(path).add(new Line(path, number, line.substring(1)));
        if (trigger.matcher(line).find()) {
          rescanned.add(path);
        }
        number++;
      } else if (line.startsWith("-") && path != null) {
        if (trigger.matcher(line).find()) {
          rescanned.add(path);
        }
      } else if (line.startsWith(" ")) {
        // a context line, in case Git merged hunks despite --inter-hunk-context=0
        number++;
      }
    }
    for (Map.Entry<String, List<Line>> entry : added.entrySet()) {
      lines.addAll(
          rescanned.contains(entry.getKey())
              ? allLines(source, entry.getKey())
              : entry.getValue());
    }
    return lines;
  }

  static List<Line> allLines(Source source, String path) {
    List<Line> lines = new ArrayList<>();
    String[] text = source.read(path).split("\n", -1);
    int count = text.length > 0 && text[text.length - 1].isEmpty() ? text.length - 1 : text.length;
    for (int i = 0; i < count; i++) {
      lines.add(new Line(path, i + 1, text[i]));
    }
    return lines;
  }

  /** The three lists as printable lines. */
  static List<String> lookup(Source source, String base, List<String> paths) {
    List<Marked> marked = findMarked(source);
    if (marked.isEmpty()) {
      return List.of("No contract annotations found.");
    }
    List<String> out = new ArrayList<>(List.of("== 1. Marked elements"));
    List<String> roots = names(marked, "implied");
    List<String> subtypes = findSubtypes(source, roots);
    marked.forEach(m -> out.add(m.toString()));
    subtypes.forEach(t -> out.add("implied " + t + " (subtype)"));

    Set<String> types = new TreeSet<>(names(marked, "type", "implied"));
    types.addAll(subtypes);
    Set<String> methods = new TreeSet<>(names(marked, "method"));
    Set<String> fields = new TreeSet<>();
    Set<String> heldMethods = new TreeSet<>();
    findHolders(source, types, fields, heldMethods);
    fields.addAll(names(marked, "field"));
    out.add("");
    out.add("== 2. Fields and methods declared with a marked type (one hop)");
    List<String> holders = new ArrayList<>(fields);
    holders.addAll(heldMethods);
    out.addAll(wrap(holders, 100));

    List<String> changed =
        paths != null && !paths.isEmpty()
            ? paths
            : Arrays.stream(source.diff(base, true).split("\n")).filter(p -> !p.isEmpty()).toList();
    Map<String, Set<String>> receivers = findLocals(source, changed, types);
    Set<String> words = new TreeSet<>(types);
    words.addAll(methods);
    words.addAll(fields);
    List<Pattern> uses = new ArrayList<>();
    uses.add(Pattern.compile("(?:^|[^\\w])(" + alternation(words) + ")(?:[^\\w]|$)"));
    if (!heldMethods.isEmpty()) {
      // a nested declarer is often qualified by its outer class (Outer.Inner.method), so a dot may
      // precede the match
      uses.add(Pattern.compile("(?:^|[^\\w])(" + alternation(heldMethods) + ")\\s*\\("));
    }
    Map<String, List<Pattern>> perFile = new LinkedHashMap<>();
    receivers.forEach(
        (path, locals) -> {
          List<Pattern> patterns = new ArrayList<>(uses);
          patterns.add(Pattern.compile("(?:^|[^\\w.])(" + alternation(locals) + ")\\s*\\."));
          perFile.put(path, patterns);
        });
    out.add("");
    out.add("== 3. Lines that use them");
    for (Line line : linesToCheck(source, base, paths)) {
      if (COMMENT_LINE.matcher(line.text()).find()) {
        continue;
      }
      for (Pattern pattern : perFile.getOrDefault(line.path(), uses)) {
        Matcher match = pattern.matcher(line.text());
        if (match.find()) {
          out.add(line.path() + ":" + line.number() + ": [" + match.group(1) + "] " + line.text());
          break;
        }
      }
    }
    return out;
  }

  private static List<String> names(List<Marked> marked, String... kinds) {
    List<String> wanted = List.of(kinds);
    return marked.stream().filter(m -> wanted.contains(m.kind())).map(Marked::name).toList();
  }

  private static String alternation(Collection<String> names) {
    return names.stream().map(Pattern::quote).collect(Collectors.joining("|"));
  }

  /** A git grep -E pattern matching any of names as a whole word. */
  private static String words(Collection<String> names) {
    return "(^|[^A-Za-z0-9_])(" + String.join("|", new TreeSet<>(names)) + ")([^A-Za-z0-9_]|$)";
  }

  /** Greedy word wrap at width; one empty line when there are no words. */
  static List<String> wrap(List<String> words, int width) {
    List<String> lines = new ArrayList<>();
    StringBuilder line = new StringBuilder();
    for (String word : words) {
      if (line.length() > 0 && line.length() + 1 + word.length() > width) {
        lines.add(line.toString());
        line.setLength(0);
      }
      if (line.length() > 0) {
        line.append(' ');
      }
      line.append(word);
    }
    lines.add(line.toString());
    return lines;
  }

  static String defaultBase(Path top, String rev) {
    Result result =
        run(top, List.of("git", "merge-base", rev != null ? rev : "HEAD", "origin/master"));
    if (result.code() != 0) {
      throw new LookupException("No merge base with origin/master; pass --diff-base.");
    }
    return result.out().strip();
  }

  private static final String USAGE =
      "usage: tooling/contract-lookup/contract-lookup"
          + " [--diff-base SHA] [--rev REV] [--paths FILE ...]\n\n"
          + "  --diff-base SHA  the merge base the review diffs against"
          + " (default: the merge base with origin/master)\n"
          + "  --rev REV        scan this commit instead of the working tree\n"
          + "  --paths FILE ... a direct review of files: list 3 covers every line of them";

  public static void main(String[] args) {
    try {
      String base = null;
      String rev = null;
      List<String> rawPaths = new ArrayList<>();
      for (int i = 0; i < args.length; i++) {
        switch (args[i]) {
          case "--diff-base" -> base = value(args, ++i);
          case "--rev" -> rev = value(args, ++i);
          case "--paths" -> {
            while (i + 1 < args.length && !args[i + 1].startsWith("--")) {
              rawPaths.add(args[++i]);
            }
            if (rawPaths.isEmpty()) {
              throw new LookupException("--paths needs at least one file\n\n" + USAGE);
            }
          }
          case "-h", "--help" -> {
            System.out.println(USAGE);
            return;
          }
          default -> throw new LookupException("unknown argument " + args[i] + "\n\n" + USAGE);
        }
      }
      Path cwd = Path.of("").toAbsolutePath().toRealPath();
      Result top = run(cwd, List.of("git", "rev-parse", "--show-toplevel"));
      if (top.code() != 0) {
        throw new LookupException("Run this inside the repository.");
      }
      Path root = Path.of(top.out().strip()).toRealPath();
      List<String> paths = new ArrayList<>();
      for (String raw : rawPaths) {
        Path file = cwd.resolve(raw).normalize();
        if (!file.startsWith(root)) {
          throw new LookupException("Not in the repository: " + raw);
        }
        String path = root.relativize(file).toString();
        if (rev == null) {
          if (!Files.isRegularFile(file) || !file.toRealPath().startsWith(root)) {
            throw new LookupException("No such file in the repository: " + raw);
          }
        } else if (run(root, List.of("git", "cat-file", "-e", rev + ":" + path)).code() != 0) {
          // with --rev the file is read from the commit, so it need not exist on disk, but it must
          // exist there: a missing one would read as empty and look like a file with no hits
          throw new LookupException("No such file in " + rev + ": " + raw);
        }
        paths.add(path);
      }
      if (paths.isEmpty() && base == null) {
        base = defaultBase(root, rev);
      }
      System.out.println(String.join("\n", lookup(new Source(root, rev), base, paths)));
    } catch (LookupException | IOException e) {
      System.err.println(e.getMessage());
      System.exit(1);
    }
  }

  private static String value(String[] args, int i) {
    if (i >= args.length || args[i].startsWith("--")) {
      throw new LookupException(args[i - 1] + " needs a value\n\n" + USAGE);
    }
    return args[i];
  }
}
