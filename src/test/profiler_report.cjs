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
capture.frames[0].cpu = { frameIntervalNs: 21e6, spans: [span(5, 'frame', 18e6), span(6, 'scene-lock', 10e6)] };
capture.frames[1].cpu = { frameIntervalNs: 6e6, spans: [span(7, 'frame', 3e6)] };
context.load(capture);
assert.equal(elements.get('costs').children.length, 2, 'GPU totals must not include CPU or pacing');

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
console.log('Profiler report checks passed');
