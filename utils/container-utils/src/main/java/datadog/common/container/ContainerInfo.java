package datadog.common.container;

import datadog.trace.config.inversion.ConfigHelper;
import de.thetaphi.forbiddenapis.SuppressForbidden;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.text.ParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Parses container information from /proc/self/cgroup. Implementation based largely on
 * Qard/container-info
 *
 * <p>Also works out the Kubernetes pod UID and container name, from the variables the Datadog
 * Admission Controller injects, from /proc/self/cgroup (cgroup v1), or from the kubelet paths in
 * /proc/self/mountinfo (cgroup v2 with a private cgroup namespace).
 */
@SuppressForbidden
@SuppressFBWarnings(
    value = "DMI_HARDCODED_ABSOLUTE_FILENAME",
    justification = "DEFAULT_CGROUP_MOUNT_PATH, MOUNTINFO_DEFAULT_PROCFILE"
)
public class ContainerInfo {
  private static final Logger log = LoggerFactory.getLogger(ContainerInfo.class);
  private static final Path CGROUP_DEFAULT_PROCFILE = Paths.get("/proc/self/cgroup");
  private static final Path DEFAULT_CGROUP_MOUNT_PATH = Paths.get("/sys/fs/cgroup");
  private static final Path HOST_GROUP_NAMESPACE = Paths.get("/proc/self/ns/cgroup");
  private static final Path MOUNTINFO_DEFAULT_PROCFILE = Paths.get("/proc/self/mountinfo");
  /**
   * Set by the Datadog Admission Controller to the pod UID.
   */
  private static final String ENTITY_ID_ENV = "DD_ENTITY_ID";
  private static final String EXTERNAL_ENV_POD_UID_PREFIX = "pu-";
  private static final String EXTERNAL_ENV_CONTAINER_NAME_PREFIX = "cn-";
  // The second part is the PCF/Garden regexp. We assume no suffix ($) to avoid matching pod UIDs
  // See https://github.com/DataDog/datadog-agent/blob/7.40.x/pkg/util/cgroups/reader.go#L50
  private static final String UUID_REGEX =
      "[0-9a-f]{8}[-_][0-9a-f]{4}[-_][0-9a-f]{4}[-_][0-9a-f]{4}[-_][0-9a-f]{12}|[0-9a-f]"
      + "{8}(?:-[0-9a-f]{4}){4}$";
  private static final String CONTAINER_REGEX = "[0-9a-f]{64}";
  private static final String TASK_REGEX = "[0-9a-f]{32}-\\d+";
  private static final Pattern LINE_PATTERN = Pattern.compile("(\\d+):([^:]*):(.+)$");
  private static final Pattern POD_PATTERN =
      Pattern.compile("(?:.+)?pod(" + UUID_REGEX + ")(?:.slice)?$");
  private static final Pattern CONTAINER_PATTERN = Pattern.compile(
      "(?:.+)?(" + UUID_REGEX + "|" + CONTAINER_REGEX + "|" + TASK_REGEX + ")(?:.scope)?$"
  );
  private static final ContainerInfo INSTANCE;
  private static final long PROC_CGROUP_INIT_INO = 0xEFFFFFFBL;
  private static final String CGROUPV1_BASE_CONTROLLER = "memory";
  private static final String CGROUPV2_BASE_CONTROLLER = "";
  /**
   * Environment variable injected by the Datadog Cluster Agent admission controller into
   * application containers, as {@code it-<init>,cn-<container name>,pu-<pod uid>}. It is not meant
   * to be set by users.
   */
  private static final String EXTERNAL_ENV_VARIABLE = "DD_EXTERNAL_ENV";
  public static final String DATADOG_CONTAINER_ID = "Datadog-Container-ID";
  public static final String DATADOG_ENTITY_ID = "Datadog-Entity-ID";
  public static final String DATADOG_EXTERNAL_ENV = "Datadog-External-Env";
  private static final String ENTITY_ID;
  private static final long FALLBACK_CGROUP_INODE;
  private static final String EXTERNAL_ENV;
  @SuppressFBWarnings("PA_PUBLIC_PRIMITIVE_ATTRIBUTE")
  public String containerId;
  @SuppressFBWarnings("PA_PUBLIC_PRIMITIVE_ATTRIBUTE")
  public String containerTagsHash;
  @SuppressFBWarnings("PA_PUBLIC_PRIMITIVE_ATTRIBUTE")
  public String podId;
  @SuppressFBWarnings("PA_PUBLIC_PRIMITIVE_ATTRIBUTE")
  public List<CGroupInfo> cGroups = new ArrayList<>();

  public String getContainerId() {
    return containerId;
  }

  public void setContainerId(String containerId) {
    this.containerId = containerId;
  }

  public String getContainerTagsHash() {
    return containerTagsHash;
  }

  public void setContainerTagsHash(String containerTagsHash) {
    this.containerTagsHash = containerTagsHash;
  }

  public String getPodId() {
    return podId;
  }

  public void setPodId(String podId) {
    this.podId = podId;
  }

  public List<CGroupInfo> getCGroups() {
    return cGroups;
  }

  public void setcGroups(List<CGroupInfo> cGroups) {
    this.cGroups = cGroups;
  }

  /**
   * Returns the entity id to send as the {@code Datadog-Entity-ID} header: the container id when
   * known, otherwise the cgroup inode, or {@code null} if neither is available.
   */
  public @Nullable String getEntityId() {
    return ENTITY_ID;
  }

  /**
   * Returns the value of the {@code DD_EXTERNAL_ENV} environment variable injected by the Datadog
   * Cluster Agent admission controller, to be sent as the {@code Datadog-External-Env} header, or
   * {@code null} if it is unset, empty or not a valid HTTP header value.
   */
  public @Nullable String getExternalEnv() {
    return EXTERNAL_ENV;
  }

  /**
   * Passes each available origin detection header ({@code name}, {@code value}) from {@code
   * containerInfo} to {@code consumer}.
   */
  public static void forEachOriginHeader(
      ContainerInfo containerInfo,
      BiConsumer<String, String> consumer
  ) {
    String containerId = containerInfo.getContainerId();
    if (containerId != null) {
      consumer.accept(DATADOG_CONTAINER_ID, containerId);
    }
    String entityId = containerInfo.getEntityId();
    if (entityId != null) {
      consumer.accept(DATADOG_ENTITY_ID, entityId);
    }
    String externalEnv = containerInfo.getExternalEnv();
    if (externalEnv != null) {
      consumer.accept(DATADOG_EXTERNAL_ENV, externalEnv);
    }
  }

  static {
    ContainerInfo containerInfo = new ContainerInfo();
    if (ContainerInfo.isRunningInContainer()) {
      try {
        containerInfo = ContainerInfo.fromDefaultProcFile();
      } catch (final IOException | ParseException e) {
        log.error("Unable to parse proc file");
      }
    }

    INSTANCE = containerInfo;

    FALLBACK_CGROUP_INODE = fallbackCgroupInode(
        containerInfo,
        isHostCgroupNamespace(),
        DEFAULT_CGROUP_MOUNT_PATH
    );
    ENTITY_ID = entityId(containerInfo.getContainerId(), FALLBACK_CGROUP_INODE);
    EXTERNAL_ENV = sanitizeExternalEnv(ConfigHelper.env(EXTERNAL_ENV_VARIABLE));
  }

  /**
   * Resolves the pod identity on first use, so only the JVMs that build the OTLP metrics resource
   * pay for reading /proc/self/mountinfo.
   */
  private static final class PodIdentityHolder {
    static final PodIdentity POD_IDENTITY = PodIdentity.resolve(
        ConfigHelper.env(ENTITY_ID_ENV),
        ConfigHelper.env(EXTERNAL_ENV_VARIABLE),
        INSTANCE.getPodId(),
        hasContainerIdentity(INSTANCE.getContainerId(), FALLBACK_CGROUP_INODE),
        MOUNTINFO_DEFAULT_PROCFILE
    );
  }

  /**
   * Whether a container identity is known: the container ID, or a fallback cgroup inode, which only
   * exists outside the host cgroup namespace (e.g. cgroup v2 with a private cgroup namespace).
   * False on a bare-metal or VM host, and where there are no cgroups. Unlike {@link
   * #isRunningInContainer()}, which is true whenever /proc/self/cgroup is readable.
   */
  static boolean hasContainerIdentity(@Nullable String containerId, long cgroupInode) {
    return hasContainerId(containerId) || cgroupInode > 0;
  }

  /**
   * Returns the entity ID the Agent uses to find this container: {@code cid-<container id>} when
   * the container ID is known, else {@code in-<cgroup inode>}, else null.
   */
  static @Nullable String entityId(@Nullable String containerId, long cgroupInode) {
    if (hasContainerId(containerId)) {
      return "cid-" + containerId;
    }
    return cgroupInode > 0 ? "in-" + cgroupInode : null;
  }

  /**
   * Returns the cgroup inode to identify the container by when its ID is unknown; the Agent maps it
   * back to the container. Returns 0 when the container ID is known, when running in the host
   * cgroup namespace, or when it can't be read.
   */
  static long fallbackCgroupInode(
      ContainerInfo containerInfo,
      boolean isHostCgroupNamespace,
      Path cgroupMountPath
  ) {
    if (hasContainerId(containerInfo.getContainerId()) || isHostCgroupNamespace) {
      return 0;
    }
    return readCgroupInode(cgroupMountPath, containerInfo.getCGroups());
  }

  private static boolean hasContainerId(@Nullable String containerId) {
    return containerId != null && !containerId.isEmpty();
  }

  /**
   * Returns the value of the {@code prefix} entry of a {@code DD_EXTERNAL_ENV} value, e.g. {@code
   * cn-} in {@code it-false,cn-app,pu-<uid>}, or null.
   */
  static @Nullable String externalEnvValue(@Nullable String externalEnv, String prefix) {
    if (externalEnv == null) {
      return null;
    }
    for (String entry : externalEnv.split(",")) {
      String trimmed = entry.trim();
      if (trimmed.startsWith(prefix) && trimmed.length() > prefix.length()) {
        return trimmed.substring(prefix.length());
      }
    }
    return null;
  }

  /**
   * Returns the external environment value to forward to the Datadog Agent, or {@code null} if it
   * should not be sent. The value is forwarded unparsed, after trimming surrounding whitespace and
   * control characters; it is discarded when empty or when it contains characters that are not
   * allowed in an HTTP header value.
   */
  static @Nullable String sanitizeExternalEnv(@Nullable String externalEnv) {
    if (externalEnv == null) {
      return null;
    }

    String value = externalEnv.trim();
    if (value.isEmpty()) {
      return null;
    }

    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if ((c < 0x20 && c != '\t') || c >= 0x7f) {
        // the admission controller sets this value, so a malformed one silently disables this
        // origin detection fallback
        log.warn(
            "Ignoring {} because it contains characters not allowed in an HTTP header value",
            EXTERNAL_ENV_VARIABLE
        );
        return null;
      }
    }

    return value;
  }

  /**
   * Checks if the agent is running in the host cgroup namespace.
   */
  static boolean isHostCgroupNamespace() {
    // Currently, host namespace inode number is hardcoded, which can be used to detect if it's
    // running in host namespace or not (does not work when running in DinD)
    // https://github.com/torvalds/linux/blob/5859a2b1991101d6b978f3feb5325dad39421f29/include/linux/proc_ns.h#L41-L49
    return readInode(HOST_GROUP_NAMESPACE) == PROC_CGROUP_INIT_INO;
  }

  /**
   * Returns the inode of the cgroup controller if it exists, otherwise 0. It first tries the cgroup
   * v1 "memory" controller, then the cgroup v2 one.
   */
  static long readCgroupInode(Path cgroupMountPath, List<CGroupInfo> cgroups) {
    for (String controller : Arrays.asList(CGROUPV1_BASE_CONTROLLER, CGROUPV2_BASE_CONTROLLER)) {
      for (CGroupInfo cgroup : cgroups) {
        if (cgroup.getControllers().contains(controller)) {
          Path path = Paths.get(cgroupMountPath.toString(), controller, cgroup.getPath());
          long inode = readInode(path);
          // ignore invalid and root inode
          if (inode > 2) {
            return inode;
          }
        }
      }
    }
    return 0;
  }

  /**
   * @return 0 - if it couldn't read inode
   */
  static long readInode(Path path) {
    try {
      return (long) Files.getAttribute(path, "unix:ino");
    } catch (Exception e) {
      log.debug("Unable to read cgroup inode of {} because of {}", path, e.getClass());
    }
    return 0;
  }

  public static class CGroupInfo {
    public int id;
    public String path;
    public List<String> controllers;
    public String containerId;
    public String podId;

    public int getId() {
      return id;
    }

    public void setId(int id) {
      this.id = id;
    }

    public String getPath() {
      return path;
    }

    public void setPath(String path) {
      this.path = path;
    }

    public List<String> getControllers() {
      return controllers;
    }

    public void setControllers(List<String> controllers) {
      this.controllers = controllers;
    }

    public String getContainerId() {
      return containerId;
    }

    public void setContainerId(String containerId) {
      this.containerId = containerId;
    }

    public String getPodId() {
      return podId;
    }

    public void setPodId(String podId) {
      this.podId = podId;
    }
  }

  public static ContainerInfo get() {
    return INSTANCE;
  }

  /**
   * Returns the cgroup inode to identify this container by when its ID is unknown, or 0 when the
   * container ID is known or the inode can't be used. The inode is only exposed under the
   * conditions described in {@link #fallbackCgroupInode}.
   */
  public static long getFallbackCgroupInode() {
    return FALLBACK_CGROUP_INODE;
  }

  /**
   * Returns the Kubernetes pod UID, or null when not running in a Kubernetes pod.
   */
  public static @Nullable String getPodUid() {
    return PodIdentityHolder.POD_IDENTITY.podUid;
  }

  /**
   * Returns the Kubernetes container name, or null when unknown.
   */
  public static @Nullable String getContainerName() {
    return PodIdentityHolder.POD_IDENTITY.containerName;
  }

  public static boolean isRunningInContainer() {
    return Files.isReadable(CGROUP_DEFAULT_PROCFILE);
  }

  public static ContainerInfo fromDefaultProcFile() throws IOException, ParseException {
    return fromProcFile(CGROUP_DEFAULT_PROCFILE);
  }

  static ContainerInfo fromProcFile(Path path) throws IOException, ParseException {
    // The kernel emits raw cgroup pathname bytes without a charset declaration. Keep the existing
    // JVM-default decoding for compatibility with deployments that configure file.encoding.
    final String content = new String(Files.readAllBytes(path), Charset.defaultCharset());
    if (content.isEmpty()) {
      log.debug("Proc file is empty");
      return new ContainerInfo();
    }
    return parse(content);
  }

  public static ContainerInfo parse(final String cgroupsContent) throws ParseException {
    final ContainerInfo containerInfo = new ContainerInfo();

    final String[] lines = cgroupsContent.split("\n");
    for (final String line : lines) {
      final CGroupInfo cGroupInfo = parseLine(line);

      containerInfo.getCGroups().add(cGroupInfo);

      if (cGroupInfo.getPodId() != null) {
        containerInfo.setPodId(cGroupInfo.getPodId());
      }

      replaceContainerIdIfBetter(containerInfo, cGroupInfo);
    }

    return containerInfo;
  }

  /**
   * Keeps the best available container id candidate across cgroup lines.
   *
   * <p>Some environments expose both detailed cgroup-v1 controller paths and a cgroup-v2 membership
   * path (0::...) where the tail can be task-level and less specific.
   */
  private static void replaceContainerIdIfBetter(
      ContainerInfo currentContainerInfo,
      CGroupInfo candidate
  ) {
    String candidateContainerId = candidate.getContainerId();
    if (candidateContainerId == null) {
      return;
    }

    String currentContainerId = currentContainerInfo.getContainerId();
    if (currentContainerId != null
        && currentContainerId.matches(CONTAINER_REGEX)
        && candidateContainerId.matches(TASK_REGEX)
        && currentContainerInfo.getPodId() != null
        && candidate.getPodId() == null) {
      // Do not replace a pod-scoped container id with a task-scoped id from a less specific path.
      // This protects hybrid cgroup output where trailing 0:: lines contain only task ids.
      return;
    }

    currentContainerInfo.setContainerId(candidateContainerId);
  }

  static CGroupInfo parseLine(final String line) throws ParseException {
    final Matcher matcher = LINE_PATTERN.matcher(line);

    if (!matcher.matches()) {
      throw new ParseException("Unable to match cgroup", 0);
    }

    final CGroupInfo cGroupInfo = new CGroupInfo();
    cGroupInfo.setId(Integer.parseInt(matcher.group(1)));
    cGroupInfo.setControllers(Arrays.asList(matcher.group(2).split(",")));

    final String path = matcher.group(3);
    final String[] pathParts = path.split("/");

    cGroupInfo.setPath(path);

    if (pathParts.length >= 1) {
      final Matcher containerIdMatcher = CONTAINER_PATTERN.matcher(pathParts[pathParts.length - 1]);
      final String containerId = containerIdMatcher.matches() ? containerIdMatcher.group(1) : null;
      cGroupInfo.setContainerId(containerId);
    }

    if (pathParts.length >= 2) {
      final Matcher podIdMatcher = POD_PATTERN.matcher(pathParts[pathParts.length - 2]);
      final String podId = podIdMatcher.matches() ? podIdMatcher.group(1) : null;
      cGroupInfo.setPodId(podId);
    }

    return cGroupInfo;
  }

  /**
   * The Kubernetes pod UID and container name, each null when unknown.
   */
  static final class PodIdentity {
    // compiled with this class, so only the lazy pod lookup pays for them
    private static final String POD_UID_REGEX =
        "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";
    private static final Pattern POD_UID_PATTERN = Pattern.compile(POD_UID_REGEX);
    // The kubelet root varies (e.g. /var/lib/kubelet), so only match on what follows it
    private static final Pattern KUBELET_POD_PATTERN =
        Pattern.compile("/pods/(" + POD_UID_REGEX + ")/(?:containers/([a-z0-9][-a-z0-9]*)/)?");
    static final PodIdentity NONE = new PodIdentity(null, null);

    /**
     * Returns the first valid pod UID among those of the Admission Controller ({@code
     * DD_ENTITY_ID}, then the {@code pu-} entry of {@code DD_EXTERNAL_ENV}) and the cgroup one, or
     * null.
     */
    static @Nullable String firstValidPodUid(
        @Nullable String entityIdEnv,
        @Nullable String externalEnvPodUid,
        @Nullable String cgroupPodId
    ) {
      if (isPodUid(entityIdEnv)) {
        return entityIdEnv;
      }
      if (isPodUid(externalEnvPodUid)) {
        return externalEnvPodUid;
      }
      if (cgroupPodId != null) {
        // the systemd cgroup driver writes the pod UID with underscores
        String podUid = cgroupPodId.replace('_', '-');
        if (isPodUid(podUid)) {
          return podUid;
        }
      }
      return null;
    }

    private static boolean isPodUid(@Nullable String value) {
      return value != null && POD_UID_PATTERN.matcher(value).matches();
    }

    @Nullable
    final String podUid;
    @Nullable
    final String containerName;

    PodIdentity(@Nullable String podUid, @Nullable String containerName) {
      this.podUid = podUid;
      this.containerName = containerName;
    }

    /**
     * Takes the pod UID from {@code DD_ENTITY_ID}, the {@code pu-} entry of {@code
     * DD_EXTERNAL_ENV}, or the cgroup, and the container name from the {@code cn-} entry. Reads
     * {@code mountinfo} only for what is still missing, and only when {@code hasContainerIdentity}.
     */
    static PodIdentity resolve(
        @Nullable String entityIdEnv,
        @Nullable String externalEnv,
        @Nullable String cgroupPodId,
        boolean hasContainerIdentity,
        Path mountinfo
    ) {
      String podUid = firstValidPodUid(
          entityIdEnv,
          externalEnvValue(externalEnv, EXTERNAL_ENV_POD_UID_PREFIX),
          cgroupPodId
      );
      String containerName = externalEnvValue(externalEnv, EXTERNAL_ENV_CONTAINER_NAME_PREFIX);
      if (!hasContainerIdentity || (podUid != null && containerName != null)) {
        return new PodIdentity(podUid, containerName);
      }
      PodIdentity mounted = fromMountinfo(mountinfo);
      if (podUid == null) {
        podUid = mounted.podUid;
      }
      // only trust the mountinfo container name when it is under the pod we are in
      if (containerName == null && podUid != null && podUid.equals(mounted.podUid)) {
        containerName = mounted.containerName;
      }
      return new PodIdentity(podUid, containerName);
    }

    static PodIdentity fromMountinfo(Path path) {
      try {
        if (!Files.isReadable(path)) {
          return NONE;
        }
        return parseMountinfo(new String(Files.readAllBytes(path), Charset.defaultCharset()));
      } catch (IOException | RuntimeException e) {
        log.debug("Unable to read {} because of {}", path, e.getClass());
        return NONE;
      }
    }

    /**
     * Returns the pod UID and container name of the kubelet paths in /proc/self/mountinfo, such as
     * {@code .../kubelet/pods/<pod uid>/containers/<container name>/<id> /dev/termination-log}.
     * These paths are there even on cgroup v2 with a private cgroup namespace, where
     * /proc/self/cgroup only has {@code 0::/}. A field is null when no path has it, or when paths
     * disagree (e.g. another pod's directory mounted as a volume).
     */
    static PodIdentity parseMountinfo(String mountinfoContent) {
      String podUid = null;
      String containerName = null;
      boolean conflictingPodUids = false;
      boolean conflictingContainerNames = false;
      Matcher matcher = KUBELET_POD_PATTERN.matcher(mountinfoContent);
      while (matcher.find()) {
        String matchedPodUid = matcher.group(1);
        if (podUid == null) {
          podUid = matchedPodUid;
        } else if (!podUid.equals(matchedPodUid)) {
          conflictingPodUids = true;
        }
        String matchedContainerName = matcher.group(2);
        if (matchedContainerName != null) {
          if (containerName == null) {
            containerName = matchedContainerName;
          } else if (!containerName.equals(matchedContainerName)) {
            conflictingContainerNames = true;
          }
        }
      }
      if (conflictingPodUids) {
        return NONE;
      }
      return new PodIdentity(podUid, conflictingContainerNames ? null : containerName);
    }
  }
}
