'use strict';

const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const { test } = require('node:test');
const { readCatalogue, projectSelection, calculate, fixedInteraction, measuredSelection,
  observation, matchedFeatures, inFlight, roundTraffic, trafficStatus } =
  require('../../main/resources/datadog/buildlogic/footprint/site/model.js');

test('adds signed interactions only when both integrations are enabled', () => {
  const model = { terms: [
    { requires: [], basis: 'fixed', bytes: 100 },
    { requires: ['jdbc'], basis: 'liveRequests', bytes: 24 },
    { requires: ['jdbc', 'servlet'], basis: 'liveRequests', bytes: -8 },
  ] };
  const counts = { liveRequests: 4 };
  assert.equal(calculate(model, new Set(['jdbc', 'servlet']), counts).bytes, 164);
  assert.equal(calculate(model, new Set(['jdbc']), counts).bytes, 196);
  assert.equal(calculate(model, new Set(['servlet']), counts).bytes, 100);
  assert.equal(calculate(model, new Set(['jdbc']), null), null);
});

test('search matches dependency coordinates, labels and IDs', () => {
  const feature = { id: 'jdbc', label: 'Database driver', aliases: ['com.h2database:h2'],
    modulePaths: [':instrumentation:jdbc'], modules: [{ dependencies: ['org.example:driver-adapter'] }] };
  assert.ok(matchedFeatures(feature, ' H2Database '));
  assert.ok(matchedFeatures(feature, 'driver'));
  assert.ok(matchedFeatures(feature, 'JDBC'));
  assert.ok(matchedFeatures(feature, ':instrumentation:'));
  assert.ok(matchedFeatures(feature, 'driver-adapter'));
  assert.equal(matchedFeatures(feature, 'Tomcat'), false);
});

test('converts an event rate and mean residence time to an average count', () => {
  assert.equal(inFlight(120, 35), 4.2);
  assert.equal(inFlight(0, 35), 0);
  assert.equal(inFlight(-2, 35), null);
  assert.equal(inFlight(1, NaN), null);
});

test('accepts extrapolated counts with the same integer and balance constraints', () => {
  const requests = { counts: [0, 4, 16, 64], step: 1 };
  const messages = { counts: [0, 4, 16, 64], step: 2 };
  assert.equal(trafficStatus(requests, 0), 'captured');
  assert.equal(trafficStatus(requests, 3600), 'extrapolated');
  assert.equal(trafficStatus(requests, 65), 'extrapolated');
  assert.equal(trafficStatus(requests, 64), 'captured');
  assert.equal(trafficStatus(requests, 23), 'interpolated');
  assert.equal(trafficStatus(messages, 65), 'invalid');
  assert.equal(trafficStatus(messages, 66), 'extrapolated');
  assert.equal(trafficStatus(messages, -2), 'invalid');
  assert.equal(trafficStatus(requests, 24.5), 'invalid');
  assert.equal(trafficStatus(requests, Number.MAX_SAFE_INTEGER + 1), 'invalid');
  assert.equal(trafficStatus(requests, Infinity), 'invalid');
  assert.equal(roundTraffic(messages, 160.1), 162);
  assert.equal(roundTraffic(messages, Number.MAX_SAFE_INTEGER), null);
  assert.equal(roundTraffic(requests, 1000), 1000);
  assert.equal(roundTraffic(requests, NaN), null);
  assert.equal(roundTraffic(requests, null), null);
});

test('evaluates a joint profile with one shared base and both coordinates', () => {
  const model = { phase: 'active', terms: [
    { bytes: 100, basis: 'fixed', requires: [] },
    { bytes: 11, basis: 'liveRequests', requires: ['spring'] },
    { bytes: 7, basis: 'liveMessages', requires: ['kafka'] },
    { bytes: -2, basis: 'liveMessages', requires: ['spring', 'kafka'] },
  ], validation: [
    { selection: 3, concurrentRequests: 4, concurrentMessages: 16, range: { median: 224 } },
    { selection: 3, concurrentRequests: 4, concurrentMessages: 4, range: { median: 164 } },
  ] };
  const selected = new Set(['spring', 'kafka']);
  assert.equal(calculate(model, selected, { liveRequests: 4, liveMessages: 16 }).bytes, 224);
  assert.equal(calculate(model, selected, { liveRequests: 4, liveMessages: 0 }).bytes, 144);
  assert.equal(calculate(model, selected, { liveRequests: 0, liveMessages: 16 }).bytes, 180);
  assert.equal(calculate(model, selected, { liveRequests: 0, liveMessages: 0 }).bytes, 100);
  assert.equal(calculate(model, selected, { liveRequests: 200, liveMessages: 1000 }).bytes, 7300);
  assert.equal(calculate(model, selected, { liveRequests: 4, liveMessages: null }), null);
  assert.equal(calculate(model, selected, { liveRequests: 1.5, liveMessages: 4 }), null);
  assert.equal(calculate(model, selected, { liveRequests: Number.MAX_SAFE_INTEGER + 1, liveMessages: 4 }), null);
  const overflowing = { terms: [{ bytes: Number.MAX_VALUE, basis: 'liveRequests', requires: [] }] };
  assert.equal(calculate(overflowing, selected, { liveRequests: 2 }), null);
  assert.equal(observation(model, 3, 4, 4).range.median, 164);
  assert.equal(observation(model, 3, 200, 1000), null);
});

test('explains a signed fixed correction using only its lower-order fixed terms', () => {
  const term = { bytes: -376176, requires: ['executors', 'sqs'], basis: 'fixed' };
  const model = { terms: [
    { bytes: 6310984, requires: [], basis: 'fixed' },
    { bytes: 412016, requires: ['executors'], basis: 'fixed' },
    { bytes: 313948, requires: ['sqs'], basis: 'fixed' },
    { bytes: 251488, requires: ['kafka'], basis: 'fixed' },
    { bytes: 1024, requires: ['sqs'], basis: 'liveMessages' },
    term,
  ] };
  assert.deepEqual(fixedInteraction(model, term), { before: 7036948, combined: 6660772 });
  assert.equal(calculate(model, new Set(term.requires), { liveMessages: 0 }).bytes, 6660772);
  assert.equal(calculate(model, new Set(term.requires), { liveMessages: 100 }).terms.at(-1).total, -376176);
});

test('rejects invalid numbers and term bases', () => {
  const catalogue = instrumentationCatalogue();
  const [base] = catalogue.reference.models[0].terms;
  base.bytes = '10';
  assert.throws(() => readCatalogue(JSON.stringify(catalogue)), /invalid model term/);
  base.bytes = 10;
  base.basis = 'requestRate';
  assert.throws(() => readCatalogue(JSON.stringify(catalogue)), /invalid model term/);
});

function instrumentationCatalogue() {
  const feature = (id, defaultEnabled = true) => ({ id, kind: 'instrumentation', defaultEnabled, requires: [] });
  const base = { bytes: 100, requires: [], basis: 'fixed' };
  const requests = { id: 'liveRequests', traffic: 'requests', counts: [0, 4], step: 1 };
  const messages = { id: 'liveMessages', traffic: 'messages', counts: [0, 4], step: 2 };
  return {
    schemaVersion: 4,
    features: [feature('spring-web'), feature('servlet'), feature('kafka'), feature('netty', false), feature('conditional', null)],
    mapping: { spring: ['spring-web', 'servlet'], kafka: ['kafka'] },
    reference: {
      schemaVersion: 3, status: 'validated',
      features: [{ ...feature('core'), kind: 'base' }, feature('spring'), feature('kafka')],
      coverage: { inputs: [requests, messages] },
      models: [{ phase: 'active', metric: 'heapGraphBytes', unit: 'bytes', measuredSelections: [0, 1, 2], terms: [
        base,
        { bytes: 11, requires: ['spring'], basis: 'liveRequests' },
        { bytes: 7, requires: ['kafka'], basis: 'liveMessages' },
        { bytes: -2, requires: ['spring', 'kafka'], basis: 'liveMessages' },
      ] }],
    },
  };
}

test('applies bundled measurements only when every required control is selected', () => {
  const inventory = readCatalogue(JSON.stringify(instrumentationCatalogue()));
  const selected = new Set(['spring-web', 'kafka', 'netty']);
  const counts = { liveRequests: 4, liveMessages: 4 };
  const [model] = inventory.reference.models;
  const partial = projectSelection(inventory, selected);
  assert.deepEqual(partial.omitted, ['spring-web', 'netty']);
  assert.equal(calculate(model, partial.reference, counts).bytes, 128);

  selected.add('servlet');
  const projected = projectSelection(inventory, selected);
  assert.deepEqual(projected.omitted, ['netty']);
  assert.equal(calculate(model, projected.reference, counts).bytes, 164);
  assert.equal(calculate(model, projected.reference, { ...counts, liveMessages: 0 }).bytes, 144);
  assert.equal(calculate(model, projected.reference, { ...counts, liveRequests: 0 }).bytes, 120);
  assert.equal(calculate(model, projected.reference, { liveRequests: 0, liveMessages: 0 }).bytes, 100);
});

test('distinguishes captured selections from combinations without a sample', () => {
  const { reference } = readCatalogue(JSON.stringify(instrumentationCatalogue()));
  const [model] = reference.models;
  assert.equal(measuredSelection(model, 0), true);
  assert.equal(measuredSelection(model, 3), false);
  assert.equal(measuredSelection({ repeatRanges: { 3: { median: 100 } } }, 3), true);
  assert.equal(observation(model, 3, 0, 0), null);
});

test('rejects incomplete mappings and duplicate infrastructure terms', () => {
  const catalogue = instrumentationCatalogue();
  delete catalogue.mapping.spring;
  assert.throws(() => readCatalogue(JSON.stringify(catalogue)), /invalid capture mapping/);
  catalogue.mapping.spring = ['spring-web', 'servlet'];
  catalogue.reference.models[0].terms.push(catalogue.reference.models[0].terms[0]);
  assert.throws(() => readCatalogue(JSON.stringify(catalogue)), /one fixed infrastructure term/);
});

test('directs old profile catalogues to the Gradle assembly task', () => {
  assert.throws(() => readCatalogue(JSON.stringify({ schemaVersion: 2 })), /assembleMemoryFootprintCatalogue/);
});

if (process.env.FOOTPRINT_CATALOGUE) {
  test('matches the generated catalogue predictions for every held-out observation', () => {
    const inventory = readCatalogue(readFileSync(process.env.FOOTPRINT_CATALOGUE, 'utf8'));
    const { reference } = inventory;
    assert.ok(reference.models.length);
    for (const model of reference.models) {
      for (const sample of model.validation) {
        const selected = new Set(reference.features.filter(feature => feature.kind === 'base' ||
          (sample.selection & feature.selectionBit)).map(feature => feature.id));
        const controls = new Set([...selected].flatMap(id => inventory.mapping[id] ?? []));
        const projected = projectSelection(inventory, controls);
        assert.deepEqual(projected.reference, selected);
        assert.deepEqual(projected.omitted, []);
        const estimate = calculate(model, selected,
          { liveRequests: sample.concurrentRequests, liveMessages: sample.concurrentMessages });
        assert.equal(estimate.bytes, sample.error.predictedBytes);
        assert.equal(observation(model, sample.selection, sample.concurrentRequests, sample.concurrentMessages).error, sample.error);
        assert.equal(measuredSelection(model, sample.selection), true);
      }
    }
  });
}
