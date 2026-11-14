const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
class Element {
  constructor() { this.children = []; this.style = {}; this.checked = false; this.value = '0'; }
  append(...elements) { this.children.push(...elements); }
  replaceChildren(...elements) { this.children = elements; }
  setAttribute(name, value) { this[name] = value; }
}
const elements = new Map();
const document = {
  getElementById(id) { if (!elements.has(id)) elements.set(id, new Element()); return elements.get(id); },
  createElement() { return new Element(); },
  createElementNS() { return new Element(); },
};
const source = fs.readFileSync(path.join(__dirname, '../main/resources/assets/lumina/profiler.html'), 'utf8');
const context = vm.createContext({ document });
vm.runInContext(source.split('<script>')[1].split('</script>')[0], context);
const span = (id, name, durationNs) => ({ id, parent: 0, name, startTick: '100', offsetNs: 0, durationNs });
const capture = { capturedAt: 'test', timestampPeriodNs: 1, droppedSpans: 0, frames: [
  { id: 1, spans: [span(1, 'g-frame', 5e6), span(2, 'g-gi', 4e6)] },
  { id: 2, spans: [span(3, 'g-frame', 6e6), span(4, 'g-gi', 5e6)] },
] };
context.load(capture);
assert.equal(elements.get('cpuCosts').children.length, 0);
assert.equal(elements.get('timeline').children.length, 2);
assert.equal(elements.get('cpuTimeline').children.length, 0);
capture.frames[0].cpu = { frameIntervalNs: 21e6, spans: [span(5, 'frame', 18e6), span(6, 'scene-lock', 10e6)] };
capture.frames[1].cpu = { frameIntervalNs: 6e6, spans: [span(7, 'frame', 3e6)] };
context.load(capture);
assert.equal(elements.get('cpuCosts').children.length, 3);
assert.equal(elements.get('cpuTimeline').children.length, 2);
elements.get('stage').value = 'wall/frame-interval';
context.history();
assert.equal(elements.get('history').children[0].textContent, 'Peak 21.000 ms');
elements.get('frame').value = '1';
context.timeline();
assert.equal(elements.get('cpuTimeline').children.length, 1);
assert.equal(elements.get('costs').children.length, 2, 'GPU totals must not include CPU or pacing');
console.log('Profiler report: legacy and correlated CPU/GPU captures render independently');
capture.complete = false;
capture.requestedFrames = 600;
capture.completionReason = 'World left before capture completed.';
context.load(capture);
assert.match(elements.get('status').textContent, /INCOMPLETE: 2 \/ 600/);
assert.match(elements.get('notes').textContent, /World left/);
assert.match(elements.get('takerNote').textContent, /profile.taker=true/);
context.load({ ...capture, frames: [], completionReason: 'Client stopped. Warmup: 1 / 120 GI frames' });
assert.match(elements.get('status').textContent, /Incomplete capture: 0 \/ 600/);
assert.match(elements.get('notes').textContent, /Warmup: 1 \/ 120/);
assert.equal(elements.get('costs').children.length, 0);
assert.equal(elements.get('timeline').children.length, 0);
context.history();
context.timeline();
context.load(capture);
assert.equal(elements.get('costs').children.length, 2);
console.log('Profiler report: incomplete and empty captures explain why collection stopped');

const parent = { offsetNs: 10, durationNs: 100 };
const gaps = context.uncoveredIntervals(parent, [
  { offsetNs: 0, durationNs: 20 },
  { offsetNs: 30, durationNs: 40 },
  { offsetNs: 50, durationNs: 40 },
  { offsetNs: 100, durationNs: 30 },
]);
assert.deepEqual(JSON.parse(JSON.stringify(gaps)), [
  { offsetNs: 20, durationNs: 10 }, { offsetNs: 90, durationNs: 10 },
]);
assert.equal(context.label('cpu/accel-reclaim'), 'Retired acceleration resource cleanup');
console.log('Profiler report: uncovered intervals clip and merge overlapping children');

context.load({ ...capture, taker: [{ stages: [
  { name: 'Surface scattering', ticks: 100, calls: 5 },
  { name: 'PROBE continuation 2 lanes', ticks: 48, calls: 2 },
] }] });
const [stageHeading, stageRow, probeHeading, probeRow] = elements.get('takerCosts').children;
assert.match(stageHeading.children[0].textContent, /Path stages/);
assert.equal(stageRow.children[4].textContent, '100.0%');
assert.match(probeHeading.children[0].textContent, /Subgroup counters/);
assert.equal(probeRow.children[0].textContent, 'continuation 2 lanes');
assert.equal(probeRow.children[3].textContent, '24.0');
assert.equal(probeRow.children[4].textContent, '');
console.log('Profiler report: subgroup counters stay outside shader-clock totals');
