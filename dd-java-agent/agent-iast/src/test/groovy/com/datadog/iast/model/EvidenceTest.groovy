package com.datadog.iast.model

import com.datadog.iast.model.json.VulnerabilityEncoding
import com.squareup.moshi.JsonAdapter
import com.squareup.moshi.JsonReader
import com.squareup.moshi.JsonWriter
import com.squareup.moshi.Moshi
import datadog.trace.api.iast.SourceTypes
import datadog.trace.test.util.DDSpecification
import groovy.json.JsonSlurper

import java.lang.ref.Reference
import java.lang.ref.WeakReference

import static datadog.trace.api.iast.VulnerabilityMarks.NOT_MARKED

class EvidenceTest extends DDSpecification {

  void 'test max size in the context'() {
    given:
    final maxSize = 8
    final context = new Evidence.Context(maxSize)

    when:
    final results = (0..7).collect { context.put(it.toString(), null) }

    then:
    results.every { it }
    context.get('0') == null
    context.get('7') == null

    when:
    final newPut = context.put('8', 'rejected')

    then:
    !newPut
    context.get('8') == null

    when:
    final override = context.put('7', 'another')

    then:
    override
    context.get('7') == 'another'
  }

  void 'test context edge cases with lazy initialization'() {
    given:
    final emptyContext = new Evidence.Context(2)
    final zeroContext = new Evidence.Context(0)
    final negativeContext = new Evidence.Context(-1)

    expect: 'get before any put returns null'
    emptyContext.get('missing') == null
    zeroContext.get('missing') == null
    negativeContext.get('missing') == null

    and: 'maxSize <= 0 rejects all puts'
    !zeroContext.put('k', 'v')
    zeroContext.get('k') == null
    !negativeContext.put('k', 'v')
    negativeContext.get('k') == null

    when: 'filling up to capacity and overriding'
    final put1 = emptyContext.put('k1', 'v1')
    final put2 = emptyContext.put('k2', 'v2')
    final rejected = emptyContext.put('k3', 'v3')
    final overridden = emptyContext.put('k1', 'v1-updated')

    then:
    put1
    put2
    !rejected
    overridden
    emptyContext.get('k1') == 'v1-updated'
    emptyContext.get('k2') == 'v2'
    emptyContext.get('k3') == null
  }

  void 'test evidence lazy context and moshi round-trip'() {
    given:
    final evidence = new Evidence('SELECT * FROM users')
    final other = new Evidence('SELECT * FROM users')

    when:
    final ctx = evidence.getContext()

    then:
    ctx != null
    evidence.getContext().is(ctx)
    ctx.get('database') == null

    when:
    final added = ctx.put('database', 'postgresql')

    then:
    added
    evidence.getContext().get('database') == 'postgresql'
    evidence == other
    evidence.hashCode() == other.hashCode()

    when: 'deserialized via moshi'
    final moshi = new Moshi.Builder()
      .add(Range, new JsonAdapter<Range>() {
        @Override
        Range fromJson(JsonReader reader) {
          reader.skipValue()
          return null
        }

        @Override
        void toJson(JsonWriter writer, Range value) {
          writer.nullValue()
        }
      })
      .build()
    final adapter = moshi.adapter(Evidence)
    final json = adapter.toJson(evidence)
    final deserialized = adapter.fromJson(json)

    then:
    !json.contains('database')
    deserialized == evidence
    deserialized.getContext() != null
    deserialized.getContext().get('database') == null
    deserialized.getContext().put('database', 'mysql')
    deserialized.getContext().get('database') == 'mysql'
  }

  void 'test that evidences are consolidated preventing the GC from clearing data'() {
    given:
    final String name = "Hello world!"
    final Reference<?> ref = new WeakReference<>(name)

    when:
    final source = new Source(SourceTypes.REQUEST_PARAMETER_NAME, ref, "a random value")
    final batch = vulnBatchForSource(source)

    then:
    source.getName() == name
    final parsedBefore = new JsonSlurper().parseText(VulnerabilityEncoding.toJson(batch))
    parsedBefore["sources"][0]["name"] == name

    when:
    ref.clear()

    then:
    source.getName() == Source.GARBAGE_COLLECTED_REF
    final parsedAfter = new JsonSlurper().parseText(VulnerabilityEncoding.toJson(batch))
    parsedAfter["sources"][0]["name"] == name
  }

  private static VulnerabilityBatch vulnBatchForSource(final Source source) {
    final location = Location.forClassAndMethodAndLine(EvidenceTest.name, 'vulnBatchForSource', 69)
    final evidence = new Evidence("test", [new Range(0, 4, source, NOT_MARKED)] as Range[])
    final vuln = new Vulnerability(VulnerabilityType.INSECURE_COOKIE, location, evidence)
    final batch = new VulnerabilityBatch()
    batch.add(vuln)
    return batch
  }
}
