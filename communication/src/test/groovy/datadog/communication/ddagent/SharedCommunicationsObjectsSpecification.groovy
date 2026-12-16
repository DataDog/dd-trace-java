package datadog.communication.ddagent

import static datadog.trace.api.config.TracerConfig.AGENT_HOST
import static datadog.trace.api.remoteconfig.RemoteConfigConfig.REMOTE_CONFIG_CONFIG_DESC
import static datadog.trace.api.stats.TraceStatsConfig.TRACE_STATS_CONFIG_DESC
import static datadog.trace.api.writer.WriterConfig.WRITER_CONFIG_DESC

import datadog.config.test.TestConfigs
import datadog.metrics.api.Monitoring
import datadog.trace.api.Config
import datadog.trace.test.util.DDSpecification
import okhttp3.HttpUrl
import okhttp3.OkHttpClient

class SharedCommunicationsObjectsSpecification extends DDSpecification {
  SharedCommunicationObjects sco = new SharedCommunicationObjects(false, TestConfigs.create(REMOTE_CONFIG_CONFIG_DESC))

  void 'nothing populated'() {
    given:
    Config config = Mock()

    when:
    sco.createRemaining(config)

    then:
    1 * config.agentUrl >> 'http://example.com/'
    1 * config.agentNamedPipe >> null
    1 * config.agentTimeout >> 1
    1 * config.agentUnixDomainSocket >> null
    sco.agentUrl as String == 'http://example.com/'
    sco.agentHttpClient != null
    sco.monitoring.is(Monitoring.DISABLED)

    when:
    sco.featuresDiscovery(config)

    then:
    1 * config.writerConfig >> TestConfigs.create(WRITER_CONFIG_DESC)
    1 * config.tracerMetricsEnabled >> false
    1 * config.traceStatsConfig >> TestConfigs.create(TRACE_STATS_CONFIG_DESC)
    sco.featuresDiscovery != null

    when:
    sco.configurationPoller(config)

    then:
    sco.configurationPoller != null
  }

  void 'populates ConfigurationPoller with the config endpoint'() {
    given:
    Config config = Mock()
    sco = new SharedCommunicationObjects(false, TestConfigs.create(REMOTE_CONFIG_CONFIG_DESC, "DD_REMOTE_CONFIG_URL", "http://localhost:8080/config"))

    when:
    sco.configurationPoller(config)

    then:
    0 * config.agentUrl
    sco.configurationPoller != null
  }

  void 'does not populate ConfigurationPoller when remote config is disabled'() {
    given:
    Config config = Mock()
    sco = new SharedCommunicationObjects(false, TestConfigs.create(REMOTE_CONFIG_CONFIG_DESC, "DD_REMOTE_CONFIGURATION_ENABLED", "false"))

    expect:
    sco.configurationPoller(config) == null
    !sco.remoteConfig().enabled()
  }

  void 'populates ConfigurationPoller even without config endpoint'() {
    given:
    Config config = Mock()

    when:
    sco.configurationPoller(config)

    then:
    1 * config.agentUrl >> 'http://example.com/'
    sco.configurationPoller != null
  }

  void 'createRemaining with everything populated'() {
    Config config = Mock()

    def url = HttpUrl.get("http://example.com")
    OkHttpClient okHttpClient = Mock()
    Monitoring monitoring = Mock()
    DDAgentFeaturesDiscovery agentFeaturesDiscovery = Mock()

    sco.agentUrl = url
    sco.agentHttpClient = okHttpClient
    sco.monitoring = monitoring
    sco.featuresDiscovery = agentFeaturesDiscovery

    when:
    sco.createRemaining(config)

    then:
    1 * config.isCiVisibilityEnabled()
    1 * config.getAgentTimeout()
    1 * config.isForceClearTextHttpForIntakeClient()
    0 * _
    sco.agentUrl.is(url)
    sco.agentHttpClient.is(okHttpClient)
    sco.monitoring.is(monitoring)
    sco.featuresDiscovery.is(agentFeaturesDiscovery)
  }

  void 'supports ipv6 agent host w/o brackets'() {
    given:
    injectSysConfig(AGENT_HOST, "2600:1f18:19c0:bd07:d55b::17")
    Config config = Mock()

    when:
    sco.createRemaining(config)

    then:
    1 * config.getAgentUrl() >> 'http://[2600:1f18:19c0:bd07:d55b::17]:8126'
    1 * config.agentNamedPipe >> null
    1 * config.agentTimeout >> 1
    1 * config.agentUnixDomainSocket >> null
    sco.agentUrl as String == 'http://[2600:1f18:19c0:bd07:d55b::17]:8126/'
  }

  void 'supports ipv6 agent host w/ brackets'() {
    given:
    injectSysConfig(AGENT_HOST, "[2600:1f18:19c0:bd07:d55b::17]")
    Config config = Mock()

    when:
    sco.createRemaining(config)

    then:
    1 * config.getAgentUrl() >> 'http://[2600:1f18:19c0:bd07:d55b::17]:8126'
    1 * config.agentNamedPipe >> null
    1 * config.agentTimeout >> 1
    1 * config.agentUnixDomainSocket >> null
    sco.agentUrl as String == 'http://[2600:1f18:19c0:bd07:d55b::17]:8126/'
  }

  void 'creates intake http client'() {
    when:
    def client = sco.getIntakeHttpClient()

    then:
    client != null
  }
}
