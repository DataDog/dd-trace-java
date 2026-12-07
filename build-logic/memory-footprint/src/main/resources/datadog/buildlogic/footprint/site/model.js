'use strict';

const footprintModel = (() => {
  function readCatalogue(text) {
    const data = JSON.parse(text);
    if (data?.schemaVersion !== 4) {
      throw new Error('Build a new catalogue with :dd-java-agent:assembleMemoryFootprintCatalogue.');
    }
    validateReference(data.reference);
    const controls = validateFeatures(data.features, ['product', 'instrumentation']);
    if (data.features.some(feature => ![true, false, null].includes(feature.defaultEnabled))) {
      throw new Error('The catalogue contains an invalid stock default.');
    }

    const { reference, mapping } = data;
    const features = new Set(reference.features.filter(feature => feature.kind !== 'base').map(feature => feature.id));
    if (!mapping || typeof mapping !== 'object' || Array.isArray(mapping) ||
        Object.keys(mapping).length !== features.size ||
        Object.entries(mapping).some(([id, members]) => !features.has(id) ||
          !Array.isArray(members) || !members.length || members.some(member => !controls.has(member)))) {
      throw new Error('The catalogue contains an invalid capture mapping.');
    }
    return data;
  }

  function validateFeatures(features, kinds) {
    if (!Array.isArray(features)) throw new Error('The catalogue is missing features.');
    const ids = new Set(features.map(feature => feature?.id));
    if (ids.size !== features.length || features.some(feature =>
      !feature || typeof feature.id !== 'string' || !feature.id ||
      !kinds.includes(feature.kind) ||
      (feature.aliases !== undefined && !Array.isArray(feature.aliases)) ||
      !Array.isArray(feature.requires) || feature.requires.some(id => !ids.has(id)))) {
      throw new Error('The catalogue contains an invalid feature definition.');
    }
    return ids;
  }

  function validateReference(catalogue) {
    if (catalogue?.schemaVersion !== 3 || !Array.isArray(catalogue.models) ||
        !['validated', 'validation-failed', 'incomplete'].includes(catalogue.status) ||
        (catalogue.status !== 'incomplete' && !catalogue.models.length)) {
      throw new Error('The catalogue needs a joint reference with models and validation status.');
    }
    const inputs = catalogue.coverage?.inputs;
    if (!Array.isArray(inputs) || inputs.length !== 2 ||
        inputs[0]?.id !== 'liveRequests' || inputs[1]?.id !== 'liveMessages' ||
        inputs.some(input => !Number.isSafeInteger(input.step) || input.step < 1 ||
          !Array.isArray(input.counts) || !input.counts.includes(0) ||
          input.counts.some(count => !validCount(count, input.step)))) {
      throw new Error('The joint reference needs separate request and message counts.');
    }
    const ids = validateFeatures(catalogue.features, ['base', 'product', 'instrumentation']);
    for (const model of catalogue.models) {
      if (!model || model.unit !== 'bytes' || !Array.isArray(model.terms) ||
          model.terms.some(term => !term || !Array.isArray(term.requires) ||
            term.requires.some(id => !ids.has(id)) || !['fixed', 'liveRequests', 'liveMessages'].includes(term.basis) ||
            !Number.isFinite(term.bytes))) {
        throw new Error('The catalogue contains an invalid model term.');
      }
      if (model.terms.filter(term => term.basis === 'fixed' && !term.requires.length).length !== 1) {
        throw new Error('Each reference model needs one fixed infrastructure term.');
      }
      if (model.measuredSelections !== undefined && (!Array.isArray(model.measuredSelections) ||
          model.measuredSelections.some(selection => !validCount(selection, 1)))) {
        throw new Error('The catalogue contains an invalid measured selection.');
      }
    }
  }

  function projectSelection(inventory, selected) {
    const eligible = new Set(inventory.features.filter(feature => selected.has(feature.id) &&
      feature.requires.every(id => selected.has(id))).map(feature => feature.id));
    const reference = new Set(inventory.reference.features.filter(feature => feature.kind === 'base')
      .map(feature => feature.id));
    const covered = new Set();
    for (const [id, controls] of Object.entries(inventory.mapping)) {
      if (controls.every(control => eligible.has(control))) {
        reference.add(id);
        for (const control of controls) covered.add(control);
      }
    }
    return { reference, omitted: [...selected].filter(id => !covered.has(id)) };
  }

  function calculate(model, selected, counts) {
    if (!model) return null;
    const terms = model.terms.filter(term => term.requires.every(id => selected.has(id))).map(term => {
      const count = term.basis === 'fixed' ? 1 : counts?.[term.basis];
      return { ...term, count, total: term.bytes * count };
    });
    if (terms.some(term => !validCount(term.count, 1))) return null;
    const bytes = terms.reduce((sum, term) => sum + term.total, 0);
    return Number.isFinite(bytes) ? { terms, bytes } : null;
  }

  function fixedInteraction(model, term) {
    const before = model.terms.filter(other => other.basis === 'fixed' &&
      other.requires.length < term.requires.length &&
      other.requires.every(id => term.requires.includes(id)))
      .reduce((sum, other) => sum + other.bytes, 0);
    return { before, combined: before + term.bytes };
  }

  function validCount(count, step) {
    return Number.isSafeInteger(count) && count >= 0 && count % step === 0;
  }

  function trafficStatus(axis, count) {
    if (!validCount(count, axis.step)) return 'invalid';
    const largest = axis.counts.reduce((max, measured) => Math.max(max, measured), 0);
    if (count > largest) return 'extrapolated';
    return axis.counts.includes(count) ? 'captured' : 'interpolated';
  }

  function roundTraffic(axis, average) {
    if (!Number.isFinite(average) || average < 0) return null;
    const count = Math.ceil(average / axis.step) * axis.step;
    return validCount(count, axis.step) ? count : null;
  }

  function measuredSelection(model, selection) {
    if (model?.measuredSelections) return model.measuredSelections.includes(selection);
    return Object.hasOwn(model?.repeatRanges ?? {}, selection) ||
      (model?.validation ?? []).some(entry => entry.selection === selection);
  }

  function observation(model, selection, requests, messages = 0) {
    const result = model?.validation?.find(entry =>
      entry.selection === selection && entry.concurrentRequests === requests &&
      (entry.concurrentMessages ?? 0) === messages);
    if (result) return { range: result.range, error: result.error };
    const range = model?.phase === 'active' ? null : model?.repeatRanges?.[selection];
    return range ? { range, error: null } : null;
  }

  function matchedFeatures(feature, query) {
    const modules = Array.isArray(feature.modules) ? feature.modules : [];
    const modulePaths = Array.isArray(feature.modulePaths) ? feature.modulePaths : [];
    const moduleTerms = modules.flatMap(module => module && typeof module === 'object'
      ? Object.values(module).flat() : [module]);
    const terms = [feature.id, feature.label, ...(feature.aliases ?? []), ...modulePaths, ...moduleTerms];
    const needle = query.trim().toLowerCase();
    return terms.some(term => String(term ?? '').toLowerCase().includes(needle));
  }

  function inFlight(rate, milliseconds) {
    if (![rate, milliseconds].every(value => Number.isFinite(value) && value >= 0)) return null;
    const result = rate * (milliseconds / 1000);
    return Number.isFinite(result) ? result : null;
  }

  return { readCatalogue, projectSelection, calculate, fixedInteraction, trafficStatus, roundTraffic,
    measuredSelection, observation, matchedFeatures, inFlight };
})();

if (typeof module !== 'undefined') module.exports = footprintModel;
