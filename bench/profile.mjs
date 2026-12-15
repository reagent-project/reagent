// CPU profile of the benchmark page: npm run bench:profile builds the :bench
// build with --debug (advanced compilation plus pseudo-names and a source
// map) and runs this script, both holding the machine-wide benchmark lock
// (bench/lock.sh), like bench:build and bench:run.
//
// Serves the page (bench/server.mjs), opens it in headless Chromium, starts
// the CDP sampling profiler and calls reagenttest.bench.page.run(opts). Saves
// the .cpuprofile (load it in DevTools > Performance) and prints self time
// per function and the hottest lines, mapped back to the CLJS/JS sources.
//
//   npm run bench:profile -- [options] ['<run opts JSON>']
//
// Doesn't lock by itself: to profile the last build without rebuilding, run
// bench/lock.sh node bench/profile.mjs ... (warns when not under the lock).
// --profile FILE only reads a saved profile, so it needs no lock.
//
// Run opts are those of reagenttest.bench.page.run, e.g.
// '{"groups":["table"],"warmup":3,"iterations":10}'. Options:
//   --out FILE        profile output (default target/bench/profile.cpuprofile)
//   --top N           rows per table (default 30)
//   --focus REGEX     also print inclusive/self time, callers and callees of
//                     the functions whose name matches, e.g. wrap_render
//   --interval US     sampling interval in microseconds (default 50)
//   --profile FILE    analyze an existing .cpuprofile, don't run anything
//
// Percentages are of all samples, warmup rounds and the GC between
// iterations included. Line ticks are mapped from the start of the main.js
// line, which can hold several forms, so the source line can be a little off;
// the main.js line is exact.
import fs from 'node:fs';
import { SourceMap } from 'node:module';
import path from 'node:path';
import { parseArgs } from 'node:util';
import { serve } from './server.mjs';

const root = path.resolve(import.meta.dirname, '..');
const mainJs = path.join(root, 'target/bench/js/main.js');
const { values: args, positionals } = parseArgs({
  allowPositionals: true,
  options: {
    out: { type: 'string', default: path.join(root, 'target/bench/profile.cpuprofile') },
    top: { type: 'string', default: '30' },
    focus: { type: 'string' },
    interval: { type: 'string', default: '50' },
    profile: { type: 'string' },
  },
});
const runOpts = JSON.parse(positionals[0] || '{}');
const top = Number(args.top);

async function withServer(f) {
  const server = await serve(0);
  try {
    return await f(`http://127.0.0.1:${server.address().port}/`);
  } finally {
    server.close();
  }
}

async function record(url) {
  const { chromium } = await import('@playwright/test');
  const browser = await chromium.launch({ args: ['--js-flags=--expose-gc'] });
  try {
    const page = await browser.newPage();
    page.on('pageerror', (e) => console.error('Page error:', e));
    await page.goto(url);
    await page.waitForFunction(() => window.reagenttest?.bench?.page?.run);
    const cdp = await page.context().newCDPSession(page);
    await cdp.send('Profiler.enable');
    await cdp.send('Profiler.setSamplingInterval', { interval: Number(args.interval) });
    await cdp.send('Profiler.start');
    const results = await page.evaluate((o) => window.reagenttest.bench.page.run(o), runOpts);
    const { profile } = await cdp.send('Profiler.stop');
    return { results, profile };
  } finally {
    await browser.close();
  }
}

let profile;
if (args.profile) {
  profile = JSON.parse(fs.readFileSync(args.profile, 'utf8'));
} else {
  if (!process.env.REAGENT_BENCH_LOCKED) {
    console.error('Not holding the benchmark lock: use npm run bench:profile or bench/lock.sh node bench/profile.mjs');
  }
  const res = await withServer(record);
  profile = res.profile;
  fs.mkdirSync(path.dirname(args.out), { recursive: true });
  fs.writeFileSync(args.out, JSON.stringify(profile));
  for (const r of res.results) {
    const phases = Object.entries(r.phases).map(([k, v]) => `${k} median ${v.median.toFixed(1)} ms`);
    console.log(`${r.name}: ${phases.join(', ')}`);
  }
  console.log(`Profile: ${path.relative(process.cwd(), args.out)}`);
}

// Source map: without one (build without --debug), names and lines stay as in
// main.js. A plain release build leaves an earlier main.js.map behind, so use
// it only if main.js refers to it.
const mapFile = `${mainJs}.map`;
const sourceMap = fs.readFileSync(mainJs, 'utf8').includes('//# sourceMappingURL=main.js.map')
  ? new SourceMap(JSON.parse(fs.readFileSync(mapFile, 'utf8')))
  : null;
if (!sourceMap) console.log('main.js has no source map: build with npx shadow-cljs release bench --debug');
const isMain = (url) => url.endsWith('/js/main.js');
const shortSource = (s) => s.replace(/^.*?\/(cljs|goog|reagent|reagenttest|node_modules)\//, '$1/');
function location(line0, col0) {
  const e = sourceMap?.findEntry(line0, col0);
  return e?.originalSource ? `${shortSource(e.originalSource)}:${e.originalLine + 1}` : `main.js:${line0 + 1}`;
}

const nodes = new Map(profile.nodes.map((n) => [n.id, n]));
const parent = new Map();
for (const n of profile.nodes) for (const c of n.children || []) parent.set(c, n.id);
const selfMs = new Map();
profile.samples.forEach((id, i) => selfMs.set(id, (selfMs.get(id) || 0) + profile.timeDeltas[i] / 1000));
const totalMs = [...selfMs.values()].reduce((a, b) => a + b, 0);
const pct = (ms) => `${((100 * ms) / totalMs).toFixed(1)}%`;
const fnName = (n) => n.callFrame.functionName || '(anonymous)';
const fnLabel = (n) => {
  const f = n.callFrame;
  return `${fnName(n)}  ${isMain(f.url) ? location(f.lineNumber, f.columnNumber) : f.url}`.trimEnd();
};

function printTop(title, m, fmt) {
  console.log(`\n${title}`);
  [...m.entries()]
    .sort((a, b) => b[1] - a[1])
    .slice(0, top)
    .forEach(([k, v]) => console.log(fmt(v).padStart(7), k));
}
const add = (m, k, v) => m.set(k, (m.get(k) || 0) + v);

const fnSelf = new Map();
const lineTicks = new Map();
let totalTicks = 0;
for (const n of profile.nodes) {
  add(fnSelf, fnLabel(n), selfMs.get(n.id) || 0);
  if (!isMain(n.callFrame.url)) continue;
  for (const t of n.positionTicks || []) {
    add(lineTicks, `${location(t.line - 1, 0)}  (main.js:${t.line}, in ${fnName(n)})`, t.ticks);
    totalTicks += t.ticks;
  }
}
printTop(`Self time by function (${totalMs.toFixed(0)} ms sampled)`, fnSelf, pct);
printTop(`Hottest lines in main.js (self, ${totalTicks} ticks)`, lineTicks,
  (v) => `${((100 * v) / totalTicks).toFixed(1)}%`);

if (args.focus) {
  const re = new RegExp(args.focus);
  const matches = (id) => re.test(fnName(nodes.get(id)));
  const inclMemo = new Map();
  const incl = (id) => {
    if (!inclMemo.has(id)) {
      inclMemo.set(id, (nodes.get(id).children || []).reduce((t, c) => t + incl(c), selfMs.get(id) || 0));
    }
    return inclMemo.get(id);
  };
  const outermost = (id) => {
    for (let a = parent.get(id); a; a = parent.get(a)) if (matches(a)) return false;
    return true;
  };
  const totals = new Map();
  const callers = new Map();
  const callees = new Map();
  for (const n of profile.nodes) {
    if (!matches(n.id)) continue;
    const t = totals.get(fnLabel(n)) || { incl: 0, self: 0 };
    t.self += selfMs.get(n.id) || 0;
    if (outermost(n.id)) {
      // Recursive calls are already in the outermost call's inclusive time.
      t.incl += incl(n.id);
      if (parent.has(n.id)) add(callers, fnLabel(nodes.get(parent.get(n.id))), incl(n.id));
    }
    totals.set(fnLabel(n), t);
    for (const c of n.children || []) if (!matches(c)) add(callees, fnLabel(nodes.get(c)), incl(c));
  }
  console.log(`\nFocus /${args.focus}/: inclusive and self time`);
  for (const [k, t] of totals) console.log(pct(t.incl).padStart(7), pct(t.self).padStart(7), k);
  printTop('Callers (inclusive time of the matching calls)', callers, pct);
  printTop('Callees (inclusive, other matching functions left out)', callees, pct);
}
