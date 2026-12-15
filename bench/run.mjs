// Runs the benchmark page headless (Playwright Chromium, GC between
// iterations) and prints the results. Build the page first:
// npm run bench:build.
//
//   npm run bench:run -- ['<opts json>'] [--json] [--save FILE] [--baseline FILE]
//
// opts are those of reagenttest.bench.page/run, e.g.
// '{"groups":["table"],"iterations":30}'. --json prints the results as JSON,
// --save writes them to FILE, --baseline compares the medians to a saved FILE.
//
// Doesn't lock by itself: run it with npm run bench:run or under bench/lock.sh
// (bench/lock.sh node bench/run.mjs ...), so runs and builds from several
// checkouts take turns.
import { createRequire } from 'node:module';
import fs from 'node:fs';
import { serve } from './server.mjs';

const { chromium } = createRequire(import.meta.url)('@playwright/test');

let opts = {};
let json = false;
let save = null;
let baseline = null;
const args = process.argv.slice(2);
for (let i = 0; i < args.length; i++) {
  const a = args[i];
  if (a === '--json') json = true;
  else if (a === '--save') save = args[++i];
  else if (a === '--baseline') baseline = args[++i];
  else if (a.startsWith('{')) opts = JSON.parse(a);
  else {
    console.error(`Unknown argument: ${a}`);
    process.exit(2);
  }
}

const server = await serve(0);
const browser = await chromium.launch({ args: ['--js-flags=--expose-gc'] });
let results;
try {
  const page = await browser.newPage();
  page.on('pageerror', e => console.error('Page error:', e));
  await page.goto(`http://127.0.0.1:${server.address().port}/`);
  await page.waitForFunction(() => window.reagenttest?.bench?.page?.run);
  results = await page.evaluate(o => reagenttest.bench.page.run(o), opts);
} finally {
  await browser.close();
  server.close();
}

if (save) fs.writeFileSync(save, JSON.stringify(results, null, 2));

if (json) {
  console.log(JSON.stringify(results, null, 2));
} else {
  const base = baseline
    ? Object.fromEntries(JSON.parse(fs.readFileSync(baseline, 'utf8')).map(r => [r.name, r.phases]))
    : {};
  const w = Math.max(...results.map(r => r.name.length));
  console.log(`${'scenario'.padEnd(w)}  phase      median ms  ± RME${baseline ? '   baseline (diff)' : ''}`);
  for (const { name, phases } of results) {
    for (const [phase, { median, rme }] of Object.entries(phases)) {
      const b = base[name]?.[phase]?.median;
      const diff = b == null ? '' : `   ${b.toFixed(1)} (${median >= b ? '+' : ''}${(100 * (median - b) / b).toFixed(0)}%)`;
      console.log(`${name.padEnd(w)}  ${phase.padEnd(9)}  ${median.toFixed(1).padStart(9)}  ${rme.toFixed(1).padStart(4)}%${diff}`);
    }
  }
}
