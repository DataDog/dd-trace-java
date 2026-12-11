package datadog.trace.api.git;

import static datadog.trace.api.git.GitUtils.filterSensitiveInfo;
import static datadog.trace.util.Strings.isNotBlank;
import datadog.trace.api.cache.DDCache;
import datadog.trace.api.cache.DDCaches;
import datadog.trace.api.civisibility.InstrumentationBridge;
import datadog.trace.api.civisibility.telemetry.CiVisibilityCountMetric;
import datadog.trace.api.civisibility.telemetry.tag.GitProviderDiscrepant;
import datadog.trace.api.civisibility.telemetry.tag.GitProviderExpected;
import datadog.trace.api.civisibility.telemetry.tag.GitShaDiscrepancyType;
import datadog.trace.api.civisibility.telemetry.tag.GitShaMatch;
import datadog.trace.util.Strings;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.function.Predicate;
import javax.annotation.Nullable;

public class GitInfoProvider {
  public static final GitInfoProvider INSTANCE;

  static {
    INSTANCE = new GitInfoProvider();
    INSTANCE.registerGitInfoBuilder(new UserSuppliedGitInfoBuilder());
  }

  static final String NULL_PATH_STRING = Paths.get("").toAbsolutePath().toString();
  private volatile Collection<GitInfoBuilder> builders = Collections.emptyList();
  // in regular cases git info has to be built only once,
  // but there is a rare exception:
  // when attaching to a Gradle Daemon,
  // it is possible to have builds from multiple repositories
  // executed in the same process;
  // 4 is chosen somewhat randomly, since we want to make memory footprint small
  // and having more than 4 builds from different repos running in parallel
  // in the same daemon is unlikely
  private final DDCache<String, GitInfo> gitInfoCache = DDCaches.newFixedSizeCache(4);
  // DQH - The lambda in getGitInfo was a hot allocation point, so
  // pulled the lambda into a member variable to avoid constantly allocating.
  final Function<String, GitInfo> buildGitInfoFn = this::buildGitInfo;

  public GitInfo getGitInfo() {
    return getGitInfo(null);
  }

  public GitInfo getGitInfo(@Nullable String repositoryPath) {
    if (repositoryPath == null) {
      repositoryPath = NULL_PATH_STRING;
    }

    return gitInfoCache.computeIfAbsent(repositoryPath, buildGitInfoFn);
  }

  private GitInfo buildGitInfo(String repositoryPath) {
    Evaluator evaluator = new Evaluator(repositoryPath, builders);
    GitInfo gitInfo = new GitInfo(
        evaluator.get(
            gi -> GitUtils.filterSensitiveInfo(gi.getRepositoryURL()),
            GitInfoProvider::validateGitRemoteUrl
        ),
        evaluator.get(GitInfo::getBranch, Strings::isNotBlank),
        evaluator.getIfCommitShaMatches(GitInfo::getTag, Strings::isNotBlank),
        new CommitInfo(
            evaluator.get(gi1 -> gi1.getCommit().getSha(), Strings::isNotBlank),
            new PersonInfo(
                evaluator.getIfCommitShaMatches(
                    gi -> gi.getCommit().getAuthor().getName(),
                    Strings::isNotBlank
                ),
                evaluator.getIfCommitShaMatches(
                    gi -> gi.getCommit().getAuthor().getEmail(),
                    Strings::isNotBlank
                ),
                evaluator.getIfCommitShaMatches(
                    gi -> gi.getCommit().getAuthor().getIso8601Date(),
                    Strings::isNotBlank
                )
            ),
            new PersonInfo(
                evaluator.getIfCommitShaMatches(
                    gi -> gi.getCommit().getCommitter().getName(),
                    Strings::isNotBlank
                ),
                evaluator.getIfCommitShaMatches(
                    gi -> gi.getCommit().getCommitter().getEmail(),
                    Strings::isNotBlank
                ),
                evaluator.getIfCommitShaMatches(
                    gi -> gi.getCommit().getCommitter().getIso8601Date(),
                    Strings::isNotBlank
                )
            ),
            evaluator.getIfCommitShaMatches(
                gi -> gi.getCommit().getFullMessage(),
                Strings::isNotBlank
            )
        )
    );

    InstrumentationBridge
      .getMetricCollector()
      .add(
          CiVisibilityCountMetric.GIT_COMMIT_SHA_MATCH,
          1,
          evaluator.shaDiscrepancies.isEmpty() ? GitShaMatch.TRUE : GitShaMatch.FALSE
      );
    for (ShaDiscrepancy mismatch : evaluator.shaDiscrepancies) {
      mismatch.addTelemetry();
    }

    return gitInfo;
  }

  private static boolean validateGitRemoteUrl(String s) {
    // we cannot work with URL that uses "file://" protocol
    return Strings.isNotBlank(s) && !s.startsWith("file:");
  }

  private static final class ShaDiscrepancy {
    private final GitProviderExpected expectedGitProvider;
    private final GitProviderDiscrepant discrepantGitProvider;
    private final GitShaDiscrepancyType discrepancyType;

    private ShaDiscrepancy(
        GitProviderExpected expectedGitProvider,
        GitProviderDiscrepant discrepantGitProvider,
        GitShaDiscrepancyType discrepancyType
    ) {
      this.expectedGitProvider = expectedGitProvider;
      this.discrepantGitProvider = discrepantGitProvider;
      this.discrepancyType = discrepancyType;
    }

    private void addTelemetry() {
      InstrumentationBridge
        .getMetricCollector()
        .add(
            CiVisibilityCountMetric.GIT_COMMIT_SHA_DISCREPANCY,
            1,
            expectedGitProvider,
            discrepantGitProvider,
            discrepancyType
        );
    }

    @Override
    public boolean equals(Object obj) {
      if (this == obj) {
        return true;
      }
      if (obj == null || getClass() != obj.getClass()) {
        return false;
      }
      ShaDiscrepancy that = (ShaDiscrepancy) obj;
      return expectedGitProvider.equals(that.expectedGitProvider)
          && discrepantGitProvider.equals(that.discrepantGitProvider)
          && discrepancyType.equals(that.discrepancyType);
    }

    @Override
    public int hashCode() {
      return Objects.hash(expectedGitProvider, discrepantGitProvider, discrepancyType);
    }
  }

  /**
   * Uses provided GitInfoBuilder instances to get GitInfo data.
   *
   * <p>Provided builders are sorted according to priority: those builders that are first in the
   * list have higher priority.
   *
   * <p>GitInfo is evaluated at most once for each builder, and the evaluation is lazy: if all
   * required info can be retrieved from a higher-priority builder, those with lower priority will
   * not be evaluated, except CI-provider metadata used to report checkout discrepancies.
   */
  private static final class Evaluator {
    private final String repositoryPath;
    private final Map<GitInfoBuilder, GitInfo> infos;
    private final Set<ShaDiscrepancy> shaDiscrepancies;
    private Boolean gitClientAvailable;

    private Evaluator(String repositoryPath, Collection<GitInfoBuilder> builders) {
      this.repositoryPath = repositoryPath;
      this.infos = new LinkedHashMap<>();
      this.shaDiscrepancies = new HashSet<>();
      for (GitInfoBuilder builder : builders) {
        infos.put(builder, null);
      }
    }

    private static String repositoryIdentity(String repositoryUrl) {
      String sanitized = filterSensitiveInfo(repositoryUrl);
      if (sanitized == null) {
        return null;
      }
      String identity = sanitized;
      int schemeEnd = identity.indexOf("://");
      if (schemeEnd >= 0) {
        identity = identity.substring(schemeEnd + 3);
      } else if (identity.startsWith("//")) {
        identity = identity.substring(2);
      } else {
        int hostEnd =
            identity.indexOf("]:") >= 0 ? identity.indexOf("]:") + 1 : identity.indexOf(':');
        int slash = identity.indexOf('/');
        if (hostEnd > 0 && (slash < 0 || hostEnd < slash)) {
          identity = identity.substring(0, hostEnd) + "/" + identity.substring(hostEnd + 1);
        } else {
          return sanitized;
        }
      }
      int pathStart = identity.indexOf('/');
      if (pathStart < 0) {
        return sanitized;
      }
      String host = identity.substring(0, pathStart);
      host = host.substring(host.lastIndexOf('@') + 1).toLowerCase(Locale.ROOT);
      String path = identity.substring(pathStart);
      if (path.endsWith(".git")) {
        path = path.substring(0, path.length() - 4);
      }
      return host + path;
    }

    private boolean isGitClientAvailable() {
      if (gitClientAvailable != null) {
        return gitClientAvailable;
      }
      GitInfo localInfo = null;
      String explicitSha = null;
      for (Map.Entry<GitInfoBuilder, GitInfo> entry : infos.entrySet()) {
        if (entry.getKey().providerAsExpected() == GitProviderExpected.GIT_CLIENT) {
          localInfo = entry.getKey().build(repositoryPath);
          entry.setValue(localInfo);
        } else if (entry.getKey().providerAsExpected() == GitProviderExpected.USER_SUPPLIED
            && entry.getValue() != null
            && isNotBlank(entry.getValue().getCommit().getSha())) {
          explicitSha = entry.getValue().getCommit().getSha();
        }
      }
      gitClientAvailable = localInfo != null && isNotBlank(localInfo.getCommit().getSha());
      if (gitClientAvailable && explicitSha == null) {
        for (Map.Entry<GitInfoBuilder, GitInfo> entry : infos.entrySet()) {
          if (entry.getKey().providerAsExpected() != GitProviderExpected.CI_PROVIDER) {
            continue;
          }
          GitInfo ciInfo = entry.getKey().build(repositoryPath);
          entry.setValue(ciInfo);
          String ciSha = ciInfo.getCommit().getSha();
          if (isNotBlank(ciSha) && !ciSha.equalsIgnoreCase(localInfo.getCommit().getSha())) {
            recordDiscrepancy(
                GitProviderExpected.GIT_CLIENT,
                GitProviderDiscrepant.CI_PROVIDER,
                repositoryIdentity(localInfo.getRepositoryURL()),
                ciInfo
            );
          }
        }
      }
      return gitClientAvailable;
    }

    private void recordDiscrepancy(
        GitProviderExpected expected,
        GitProviderDiscrepant actual,
        String expectedRepoIdentity,
        GitInfo info
    ) {
      String actualRepoIdentity = repositoryIdentity(info.getRepositoryURL());
      boolean repositoryMismatch = expectedRepoIdentity != null
          && actualRepoIdentity != null
          && !expectedRepoIdentity.equals(actualRepoIdentity);
      shaDiscrepancies.add(
          new ShaDiscrepancy(
              expected,
              actual,
              repositoryMismatch
              ? GitShaDiscrepancyType.REPOSITORY_DISCREPANCY
              : GitShaDiscrepancyType.COMMIT_DISCREPANCY
          )
      );
    }

    private String get(Function<GitInfo, String> function, Predicate<String> validator) {
      return get(function, validator, false);
    }

    /**
     * If a builder with a higher priority has commit SHA that differs from that of a builder with
     * lower priority, lower-priority info will be ignored.
     */
    private String getIfCommitShaMatches(
        Function<GitInfo, String> function,
        Predicate<String> validator
    ) {
      return get(function, validator, true);
    }

    private String get(
        Function<GitInfo, String> function,
        Predicate<String> validator,
        boolean checkShaIntegrity
    ) {
      String expectedCommitSha = null;
      String expectedRepoUrl = null;
      GitProviderExpected expectedGitProvider = null;

      for (Map.Entry<GitInfoBuilder, GitInfo> e : infos.entrySet()) {
        GitProviderExpected provider = e.getKey().providerAsExpected();
        if (provider != GitProviderExpected.USER_SUPPLIED) {
          boolean readableCheckout = isGitClientAvailable();
          if (readableCheckout
              ? provider != GitProviderExpected.GIT_CLIENT
              : provider == GitProviderExpected.GIT_CLIENT) {
            continue;
          }
        }
        GitInfo info = e.getValue();
        if (info == null) {
          GitInfoBuilder builder = e.getKey();
          info = builder.build(repositoryPath);
          e.setValue(info);
        }

        if (checkShaIntegrity) {
          CommitInfo currentCommit = info.getCommit();
          String currentCommitSha = currentCommit != null ? currentCommit.getSha() : null;
          if (isNotBlank(currentCommitSha)) {
            if (expectedCommitSha == null) {
              expectedCommitSha = currentCommitSha;
              expectedRepoUrl = repositoryIdentity(info.getRepositoryURL());
              expectedGitProvider = e.getKey().providerAsExpected();
            } else if (!expectedCommitSha.equalsIgnoreCase(currentCommitSha)) {
              // We already have a commit SHA from source that has higher priority.
              // Commit SHA from current source is different, so we have to skip it
              recordDiscrepancy(
                  expectedGitProvider,
                  e.getKey().providerAsDiscrepant(),
                  expectedRepoUrl,
                  info
              );
              continue;
            }
          }
        }

        String result = function.apply(info);
        if (validator.test(result)) {
          return result;
        }
      }
      return null;
    }
  }

  public synchronized void registerGitInfoBuilder(GitInfoBuilder builder) {
    List<GitInfoBuilder> updatedBuilders = new ArrayList<>(builders);
    updatedBuilders.add(builder);
    updatedBuilders.sort(Comparator.comparingInt(GitInfoBuilder::order));
    builders = updatedBuilders;
    gitInfoCache.clear();
  }

  public synchronized void invalidateCache() {
    gitInfoCache.clear();
  }
}
