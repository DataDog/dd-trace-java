package datadog.trace.api.civisibility;

import datadog.config.ConfigGroup;
import datadog.config.ConfigGroupKey;
import datadog.config.ConfigKey;
import javax.annotation.Nullable;

/**
 * The CI Visibility git settings: the git client, the upload of the git metadata, the unshallowing
 * of shallow clones, and the pull request and commit information that override the detected ones.
 */
@ConfigGroup
public abstract class CiVisibilityGitConfig {
  /** The key of the CI Visibility git settings, to load them from a config. */
  public static final ConfigGroupKey<CiVisibilityGitConfig> CI_VISIBILITY_GIT_CONFIG_DESC =
      CiVisibilityGitConfigDescriptor.INSTANCE;

  /**
   * Tells whether the git client is used to read the repository.
   *
   * @return whether the git client is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_GIT_CLIENT_ENABLED")
  public abstract boolean clientEnabled();

  /**
   * Tells whether the git metadata is uploaded to the backend.
   *
   * @return whether the git upload is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_GIT_UPLOAD_ENABLED")
  public abstract boolean uploadEnabled();

  /**
   * Tells whether the shallow clones are unshallowed before the git metadata is uploaded.
   *
   * @return whether the unshallowing is enabled
   */
  @ConfigKey("DD_CIVISIBILITY_GIT_UNSHALLOW_ENABLED")
  public abstract boolean unshallowEnabled();

  /**
   * Tells whether the unshallowing waits until the backend asks for missing commits.
   *
   * @return whether the unshallowing is deferred
   */
  @ConfigKey("DD_CIVISIBILITY_GIT_UNSHALLOW_DEFER")
  public abstract boolean unshallowDefer();

  /**
   * Returns how long the upload of the git metadata is waited for.
   *
   * @return the timeout, in milliseconds
   */
  @ConfigKey("DD_CIVISIBILITY_GIT_UPLOAD_TIMEOUT_MILLIS")
  public abstract long uploadTimeoutMillis();

  /**
   * Returns the timeout of a git command.
   *
   * @return the timeout, in milliseconds
   */
  @ConfigKey("DD_CIVISIBILITY_GIT_COMMAND_TIMEOUT_MILLIS")
  public abstract long commandTimeoutMillis();

  /**
   * Returns the name of the git remote of the repository.
   *
   * @return the remote name
   */
  @ConfigKey("DD_CIVISIBILITY_GIT_REMOTE_NAME")
  public abstract String remoteName();

  /**
   * Returns the base branch of the pull request.
   *
   * @return the branch, or {@code null} to detect it
   */
  @ConfigKey("DD_GIT_PULL_REQUEST_BASE_BRANCH")
  @Nullable
  public abstract String pullRequestBaseBranch();

  /**
   * Returns the commit SHA of the base branch of the pull request.
   *
   * @return the SHA, or {@code null} to detect it
   */
  @ConfigKey("DD_GIT_PULL_REQUEST_BASE_BRANCH_SHA")
  @Nullable
  public abstract String pullRequestBaseBranchSha();

  /**
   * Returns the SHA of the head commit of the pull request.
   *
   * @return the SHA, or {@code null} to detect it
   */
  @ConfigKey("DD_GIT_COMMIT_HEAD_SHA")
  @Nullable
  public abstract String commitHeadSha();
}
