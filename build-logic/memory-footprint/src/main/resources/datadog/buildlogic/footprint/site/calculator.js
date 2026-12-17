'use strict';

const byId = id => document.getElementById(id);
const phaseLabels = {
  startup: 'Post-startup',
  idle: 'Warmed idle',
  active: 'Active requests and messages',
  buffered: 'Blocked export',
};
const phaseNotes = {
  startup: 'Checkpoint after the agent and server start, before request warmup.',
  idle: 'Shared services and caches after warmup and drain.',
  active: 'Warmed idle plus the estimated cost of in-flight requests and messages.',
  buffered: 'Snapshot while the intake holds a trace export response.',
};
const number = new Intl.NumberFormat(undefined, { maximumFractionDigits: 2 });
const percent = new Intl.NumberFormat(undefined, { style: 'percent', maximumFractionDigits: 2 });
let catalogue;
let inventory;
let catalogueFile;
let catalogueLoad = 0;
let phase = 'active';
let optionEntries = [];

function node(tag, value) {
  const element = document.createElement(tag);
  if (value !== undefined) element.textContent = value;
  return element;
}

function bytes(value) {
  const size = Math.abs(value);
  if (size >= 1024 ** 2) return `${number.format(value / 1024 ** 2)} MiB`;
  if (size >= 1024) return `${number.format(value / 1024)} KiB`;
  return `${number.format(value)} B`;
}

function signedBytes(value) {
  return value > 0 ? `+${bytes(value)}` : bytes(value);
}

function range(values, format) {
  if (!values.length) return '';
  const min = Math.min(...values);
  const max = Math.max(...values);
  return min === max ? format(min) : `${format(min)} to ${format(max)}`;
}

function setStatus(message, state) {
  byId('status').textContent = message;
  byId('status').dataset.state = state;
}

function buildOptions() {
  const products = byId('products');
  products.replaceChildren(node('legend', 'Products'));
  const defaults = byId('default-integrations');
  const optIns = byId('opt-in-integrations');
  defaults.replaceChildren(node('h3', 'Enabled by default'));
  optIns.replaceChildren(node('h3', 'Opt-in and conditional'));
  optionEntries = inventory.features.map(feature => {
    const label = node('label');
    label.className = 'option';
    const control = node('input');
    control.type = 'checkbox';
    control.checked = feature.defaultEnabled === true;
    const name = node('span', feature.label ?? feature.id);
    if (feature.id !== feature.label) {
      const alias = feature.aliases?.[0];
      name.append(node('small', alias ? `${feature.id} / ${alias}` : feature.id));
    }
    if (feature.defaultEnabled === null) name.append(node('small', 'Default varies'));
    label.append(control, name);
    control.addEventListener('change', render);
    const group = feature.defaultEnabled === true ? defaults : optIns;
    (feature.kind === 'instrumentation' ? group : products).append(label);
    return { feature, control, label };
  });
}

function filterOptions() {
  const query = byId('search').value;
  const entries = optionEntries.filter(({ feature }) => feature.kind === 'instrumentation');
  for (const { feature, label } of entries) {
    label.hidden = !footprintModel.matchedFeatures(feature, query);
  }
  for (const group of byId('integrations').children) {
    group.hidden = !group.querySelector('.option:not([hidden])');
  }
  byId('no-matches').hidden = entries.some(({ label }) => !label.hidden);
}

function resetSelections(useDefaults) {
  for (const { feature, control } of optionEntries) {
    control.checked = useDefaults && feature.defaultEnabled === true;
  }
  render();
}

function buildPhases() {
  const buttons = Object.entries(phaseLabels).map(([id, label]) => {
    const button = node('button');
    button.className = 'phase';
    button.dataset.phase = id;
    const meter = node('meter');
    meter.setAttribute('aria-hidden', 'true');
    button.append(node('span', label), node('strong'), node('small'), meter);
    button.addEventListener('click', () => {
      phase = id;
      render();
    });
    return button;
  });
  byId('phases').replaceChildren(...buttons);
}

const trafficControls = [
  { field: 'requests', label: 'request-label', note: 'request-note' },
  { field: 'messages', label: 'message-label', note: 'message-note' },
];

function updateTraffic() {
  const average = footprintModel.inFlight(byId('traffic-rate').valueAsNumber, byId('traffic-time').valueAsNumber);
  const index = byId('rate-target').value === 'messages' ? 1 : 0;
  const axis = catalogue.coverage.inputs[index];
  const rounded = footprintModel.roundTraffic(axis, average);
  const extrapolated = footprintModel.trafficStatus(axis, rounded) === 'extrapolated';
  byId('rate-label').textContent = axis.traffic === 'messages' ? 'Messages per second' : 'Requests per second';
  byId('apply-traffic').disabled = rounded === null;
  byId('apply-traffic').dataset.count = rounded ?? '';
  byId('apply-traffic').dataset.field = trafficControls[index].field;
  if (average === null) {
    byId('traffic-result').textContent = 'Enter a finite, non-negative rate and time.';
  } else if (rounded === null) {
    byId('traffic-result').textContent = 'The rounded count exceeds the largest safe whole number.';
  } else {
    byId('traffic-result').textContent = `${number.format(average)} in flight on average (${number.format(rounded)} rounded up).${extrapolated ? ' Outside the measured range.' : ''}`;
  }
}

function selectedTraffic() {
  return catalogue.coverage.inputs.map((axis, index) => {
    const control = trafficControls[index];
    const field = byId(control.field);
    const entered = field.valueAsNumber;
    const status = footprintModel.trafficStatus(axis, entered);
    field.setAttribute('aria-invalid', status === 'invalid');
    const measured = `Measured axis counts ${axis.counts.join(', ')}.`;
    const notes = {
      invalid: `Enter a non-negative whole number up to ${number.format(Number.MAX_SAFE_INTEGER)}${axis.step > 1 ? ` in steps of ${axis.step}` : ''}.`,
      captured: measured,
      interpolated: `${measured} This count falls between measured loads.`,
      extrapolated: `${measured} This count is outside the measured range.`,
    };
    byId(control.note).textContent = notes[status];
    return { id: axis.id, count: status === 'invalid' ? null : entered, status };
  });
}

function render() {
  showCaptureStatus();
  const selected = new Set(optionEntries.filter(({ control }) => control.checked).map(({ feature }) => feature.id));
  const projection = footprintModel.projectSelection(inventory, selected);
  const targetSelection = catalogue.features.filter(feature => projection.reference.has(feature.id))
    .reduce((mask, feature) => mask | feature.selectionBit, 0);
  const traffic = selectedTraffic();
  const counts = Object.fromEntries(traffic.map(({ id, count }) => [id, count]));

  const models = new Map(catalogue.models.filter(model => model.metric === byId('metric').value)
    .map(model => [model.phase, model]));
  const estimates = new Map([...models].map(([id, model]) => [id, footprintModel.calculate(model, projection.reference, counts)]));
  const max = Math.max(1, ...[...estimates.values()].map(estimate => Math.abs(estimate?.bytes ?? 0)));
  for (const button of byId('phases').children) {
    const id = button.dataset.phase;
    const model = models.get(id);
    const estimate = estimates.get(id);
    button.setAttribute('aria-pressed', id === phase);
    button.querySelector('strong').textContent = estimate ? bytes(estimate.bytes) : 'Unavailable';
    const notes = [];
    if (model && !footprintModel.measuredSelection(model, targetSelection)) notes.push('Unmeasured combination');
    if (id === 'active' && estimate && traffic.some(axis => axis.status === 'extrapolated')) {
      notes.push('Outside measured range');
    }
    button.querySelector('small').textContent = notes.join('. ');
    const meter = button.querySelector('meter');
    meter.hidden = !estimate;
    meter.max = max;
    meter.value = Math.abs(estimate?.bytes ?? 0);
  }
  showCoverage(projection.omitted, selected);
  drawDetails(models.get(phase), estimates.get(phase), targetSelection, traffic, projection.omitted.length > 0);
}

function showCoverage(omitted, selected) {
  byId('selection-coverage').hidden = !omitted.length;
  if (!omitted.length) return;
  const labels = new Map(inventory.features.map(feature => [feature.id, feature.label ?? feature.id]));
  const bundles = Object.values(inventory.mapping);
  byId('coverage-summary').textContent = `Known subtotal. Selected integrations or products outside the estimate (${number.format(omitted.length)})`;
  byId('unmeasured-integrations').replaceChildren(...omitted.map(id => {
    const bundle = bundles.find(controls => controls.includes(id));
    const missing = bundle?.filter(control => !selected.has(control)).map(control => labels.get(control));
    const note = missing?.length ? ` (joint measurement also requires ${missing.join(', ')})` : '';
    return node('li', labels.get(id) + note);
  }));
}

function drawDetails(model, estimate, selection, traffic, partial) {
  byId('detail-title').textContent = `${phaseLabels[phase]} contributions`;
  const exportRequests = catalogue.coverage.exportRequests;
  byId('phase-note').textContent = phaseNotes[phase] + (phase === 'buffered' && exportRequests
    ? ` The capture sent ${exportRequests} requests during this phase.` : '');
  const [requests, messages] = phase === 'active' ? traffic.map(axis => axis.count) : [0, 0];
  const extrapolated = phase === 'active' && traffic.some(axis => axis.status === 'extrapolated');
  const atRest = phase === 'active' && requests === 0 && messages === 0;
  const observedPhase = atRest ? 'idle' : phase;
  const contributions = byId('contributions');
  const total = byId('total');
  const evidence = byId('evidence');
  contributions.replaceChildren();
  total.replaceChildren();
  evidence.replaceChildren();
  if (!estimate) {
    const row = contributions.insertRow();
    const cell = row.insertCell();
    cell.colSpan = 5;
    cell.textContent = 'No model is available for this phase.';
    if (model) {
      cell.textContent = traffic.some(axis => axis.status === 'invalid')
        ? 'Enter valid in-flight counts.' : 'The estimate exceeds the numeric range.';
    }
    return;
  }
  const names = new Map(catalogue.features.map(feature => [feature.id, feature.label ?? feature.id]));
  for (const term of estimate.terms) {
    const row = contributions.insertRow();
    const component = term.requires.map(id => names.get(id)).join(' + ');
    const interaction = term.requires.length > 1;
    const fixed = term.basis === 'fixed';
    const label = interaction ? `${component} adjustment` : component ||
      (fixed ? 'Agent infrastructure' : 'Core tracing');
    const lifetime = term.basis === 'liveMessages' ? 'Per in-flight message' : 'Per in-flight request';
    const cell = row.insertCell();
    cell.textContent = label;
    if (fixed && interaction) cell.append(interactionDetails(model, term, component));
    const format = interaction ? signedBytes : bytes;
    const values = [fixed ? 'Fixed' : lifetime, format(term.bytes), number.format(term.count), format(term.total)];
    for (const value of values) row.insertCell().textContent = value;
  }
  const row = total.insertRow();
  const label = node('th', partial ? 'Known subtotal' : 'Estimated total');
  label.colSpan = 4;
  label.scope = 'row';
  row.append(label, node('th', bytes(estimate.bytes)));

  const observedModel = atRest
    ? catalogue.models.find(other => other.metric === model.metric && other.phase === 'idle') : model;
  const measuredCombination = footprintModel.measuredSelection(observedModel, selection);
  const measured = measuredCombination && !extrapolated
    ? footprintModel.observation(observedModel, selection, requests, messages) : null;
  const heading = partial ? 'Capture comparison for the included selection' : 'Capture comparison';
  evidence.append(node('h3', measuredCombination && !extrapolated ? heading : 'Estimate scope'));
  if (!measuredCombination) {
    evidence.append(node('p', 'Unmeasured combination. The estimate uses the model fitted to captured combinations.'));
  }
  if (extrapolated) {
    const hasTrafficTerms = estimate.terms.some(term => term.basis !== 'fixed');
    evidence.append(node('p', hasTrafficTerms
      ? 'Extrapolated estimate. The model extends its fitted in-flight costs beyond the measured range.'
      : 'Traffic is outside the measured range. This metric uses fixed terms.'));
  }
  if (measured) {
    const { range, error } = measured;
    const comparison = error
      ? `Absolute error ${bytes(error.absoluteErrorBytes)}${error.relativeError === null ? '' : ` (${percent.format(error.relativeError)})`}. ${error.withinTarget ? 'Within' : 'Outside'} the validation target.`
      : 'This capture was used to fit the model.';
    evidence.append(node('p', `Observed median ${bytes(range.median)} (${bytes(range.min)} to ${bytes(range.max)}). ${comparison}`));
  } else if (measuredCombination && !extrapolated) {
    evidence.append(node('p', 'No separate validation result for this selection and count.'));
  }
  const snapshots = (catalogue.captures ?? []).filter(capture => capture.selection === selection)
    .flatMap(capture => capture.snapshots ?? [])
    .filter(snapshot => snapshot.phase === observedPhase && snapshot.concurrentRequests === requests &&
      (snapshot.concurrentMessages ?? 0) === messages);
  if (measuredCombination && !extrapolated && phase === 'active' && !snapshots.length &&
      requests !== null && messages !== null && estimate.terms.some(term => term.basis !== 'fixed')) {
    evidence.append(node('p', 'The model interpolates the requested traffic within the measured range.'));
  }
  if (phase === 'active') {
    const spans = range(snapshots.map(snapshot => snapshot.liveCounts?.DDSpan).filter(Number.isFinite), n => number.format(n));
    if (spans) evidence.append(node('p', `Live spans found in the graph: ${spans}.`));
  }
  if (phase === 'buffered') {
    const payload = range(snapshots.filter(snapshot => snapshot.exportBlocked)
      .map(snapshot => snapshot.blockedWirePayloadBytes).filter(Number.isFinite), bytes);
    if (payload) evidence.append(node('p', `Trace payload received by the blocked intake: ${payload} on the wire.`));
  }
  if (model.metric === 'heapGraphBytes') {
    const matched = (catalogue.accounting ?? []).filter(entry =>
      entry.selection === selection && entry.concurrentRequests === requests &&
      (entry.concurrentMessages ?? 0) === messages);
    const accounting = matched.filter(entry => entry.phase === observedPhase);
    const residual = range(accounting.map(entry => entry.unexplainedHeapBytes).filter(Number.isFinite), bytes);
    if (residual) evidence.append(node('p', `Post-GC heap outside the accounted graph: ${residual}.`));
    const metadata = range(snapshots.map(snapshot => snapshot.heapGraph?.additionalAgentMetadataBytes)
      .filter(Number.isFinite), bytes);
    if (metadata) evidence.append(node('p', `Agent class and loader metadata exclusive to the added roots: ${metadata}.`));
    const samples = range(accounting.map(entry => entry.sampledApplicationShallowDeltaBytes)
      .filter(Number.isFinite), bytes);
    if (phase === 'active' && samples) {
      evidence.append(node('p', `Shallow-size delta for sampled application objects: ${samples}.`));
    }
    if (phase === 'active') {
      const costs = catalogue.coverage.inputs.map(axis => {
        const total = estimate.terms.filter(term => term.basis === axis.id)
          .reduce((sum, term) => sum + term.total, 0);
        return `${bytes(total)} for ${axis.traffic}`;
      });
      const drained = new Map(matched.filter(entry => entry.phase === 'drained')
        .map(entry => [entry.repetition, entry.accountedGraphBytes]));
      const measuredChange = range(accounting.map(entry => entry.accountedGraphBytes - drained.get(entry.repetition))
        .filter(Number.isFinite), bytes);
      const comparison = measuredChange ? ` Observed change from drained to active: ${measuredChange}.` : '';
      evidence.append(node('p', `Estimated in-flight contribution: ${costs.join(' and ')}.${comparison}`));
    }
  }
}

function interactionDetails(model, term, component) {
  const details = node('details');
  details.className = 'interaction-detail';
  const summary = node('summary', 'Calculation');
  summary.setAttribute('aria-label', `Fixed adjustment calculation for ${component}`);
  const { before, combined } = footprintModel.fixedInteraction(model, term);
  const checkpoint = phaseLabels[model.fixedPhase ?? model.phase];
  details.append(summary, node('p',
    `${checkpoint} fixed footprint fitted for this group (${number.format(combined)} B) minus the prediction from infrastructure and smaller groups (${number.format(before)} B) gives ${number.format(term.bytes)} B. This adjustment enters the total once.`));
  return details;
}

function showCaptureStatus() {
  const metric = byId('metric');
  const metricStatus = catalogue.metricStatus?.[metric.value];
  const state = metricStatus ?? catalogue.status;
  const status = {
    validated: 'Passed capture validation',
    incomplete: 'Incomplete capture matrix',
    'validation-failed': 'Capture validation failed. Estimates are available for inspection.',
  };
  const target = Number.isFinite(catalogue.errorTarget) ? ` with a ${percent.format(catalogue.errorTarget)} error target` : '';
  const message = state === 'validated' ? `${status.validated}${target}.` : status[state];
  const label = metricStatus ? `Reference ${metric.selectedOptions[0].textContent} | ` : '';
  setStatus(`${catalogueFile} | ${label}${message}`, state === 'validated' ? 'validated' : 'error');
}

function showCatalogue() {
  catalogue = inventory.reference;
  const profile = catalogue.captures?.[0]?.profile;
  const context = [catalogue.provenance?.agentBuild ?? catalogue.provenance?.agentVersion,
    profile?.['java.runtime.version']];
  const fixture = catalogue.provenance?.workload ?? catalogue.coverage.spanTopology;
  byId('profile').textContent = context.filter(Boolean).join(' | ');
  byId('profile').hidden = !byId('profile').textContent;
  byId('workspace').hidden = !catalogue.models.length;
  if (!catalogue.models.length) {
    showCaptureStatus();
    return;
  }
  for (const [index, axis] of catalogue.coverage.inputs.entries()) {
    const control = trafficControls[index];
    const field = byId(control.field);
    field.step = axis.step;
    const example = index === 1 ? 16 : 4;
    field.value = axis.counts.includes(example) ? example : 0;
    byId(control.label).textContent = axis.label;
  }
  byId('rate-target').value = 'requests';
  byId('scope').textContent = [fixture ? `Reference fixture was ${fixture}.` : '', catalogue.coverage.boundaries,
    catalogue.coverage.exclusions?.length ? `Excluded from measurement: ${catalogue.coverage.exclusions.join(', ')}.` : '',
  ].filter(Boolean).join(' ');
  byId('search').value = '';
  phase = 'active';
  buildOptions();
  filterOptions();
  buildPhases();
  updateTraffic();
  render();
}

async function loadCatalogue(name, read, automatic = false) {
  const load = ++catalogueLoad;
  byId('workspace').hidden = true;
  byId('profile').hidden = true;
  setStatus(`Loading ${name}...`, 'loading');
  try {
    const text = await read();
    if (load !== catalogueLoad) return;
    inventory = footprintModel.readCatalogue(text);
    catalogueFile = name;
    showCatalogue();
    byId('file').hidden = automatic && catalogue.models.length > 0;
  } catch (error) {
    if (load !== catalogueLoad) return;
    byId('workspace').hidden = true;
    byId('profile').hidden = true;
    const fallback = automatic ? ' Choose a catalogue.json from the Gradle build.' : '';
    setStatus(`Could not load ${name}. ${error.message}${fallback}`, 'error');
  }
}

byId('file').addEventListener('change', event => {
  const file = event.target.files[0];
  if (file) loadCatalogue(file.name, () => file.text());
});

byId('search').addEventListener('input', filterOptions);
byId('clear-selections').addEventListener('click', () => resetSelections(false));
byId('restore-defaults').addEventListener('click', () => resetSelections(true));
byId('requests').addEventListener('input', render);
byId('messages').addEventListener('input', render);
byId('metric').addEventListener('change', render);
byId('traffic-rate').addEventListener('input', updateTraffic);
byId('traffic-time').addEventListener('input', updateTraffic);
byId('rate-target').addEventListener('change', updateTraffic);
byId('apply-traffic').addEventListener('click', event => {
  byId(event.target.dataset.field).value = event.target.dataset.count;
  phase = 'active';
  render();
});

for (const help of document.querySelectorAll('.column-help')) {
  help.addEventListener('focusin', () => delete help.dataset.dismissed);
  help.addEventListener('pointerenter', () => delete help.dataset.dismissed);
  help.addEventListener('keydown', event => {
    if (event.key === 'Escape') help.dataset.dismissed = '';
  });
}

if (location.protocol === 'http:' || location.protocol === 'https:') {
  loadCatalogue('catalogue.json', async () => {
    const response = await fetch('./catalogue.json');
    if (!response.ok) throw new Error(`HTTP ${response.status}.`);
    return response.text();
  }, true);
}
