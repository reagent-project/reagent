# Reagent

ClojureScript interface to React. Library source in `src/reagent/`, tests in `test/`.

## Layout

- `src/reagent/core.cljs` – public API; `ratom.cljs` – reactive atoms/reactions/cursors
- `src/reagent/impl/` – internals: `template.cljs` (Hiccup → React elements),
  `component.cljs` (class/function component wrapping), `util.cljs`, `batching.cljs`
- `test/reagenttest/test*.cljs` and `test/reagent/**/*_test.cljs` – tests
- `demo/`, `site/`, `prerender/` – the reagent-project.github.io site; `examples/` – sample apps
- `doc/` – user docs (markdown), `CHANGELOG.md` – add user-facing changes under an
  "Unreleased" section at the top
- `notes/` – working notes: `reactions.md` has design decisions and known gaps
  for `ratom.cljs` (add findings that aren't worth an issue there),
  `docs-review.md` the user docs review

## Tests

`reagenttest.utils/deftest` (not `cljs.test/deftest`) defines each test twice:
`--class` (default class compiler) and `--fn` (`{:function-components true}`
compiler). Use `u/*test-compiler*` / `with-render` helpers so both variants are exercised.

### Fast loop: REPL in the dev build

Start the dev server (`.claude/launch.json` → `shadow-client`, i.e.
`npx shadow-cljs watch client`), then open http://localhost:8090 in a browser so
a CLJS runtime connects. The DEV box in the bottom right corner runs the whole
test suite ("Run tests", details in the browser console); its "Run on load"
checkbox, off by default, runs it on every page load.

Then use the shadow nREPL (port in `.shadow-cljs/nrepl.port`):

```bash
clj-nrepl-eval -p $(cat .shadow-cljs/nrepl.port) "(shadow.cljs.devtools.api/repl :client)"
clj-nrepl-eval -p $(cat .shadow-cljs/nrepl.port) "(require 'reagent.impl.util-test :reload) (cljs.test/run-tests 'reagent.impl.util-test)"
```

The `repl :client` switch persists for the nREPL session. It fails with "no
runtime" if no browser has the page open. Warnings about missing
`cider.nrepl`/`refactor-nrepl` middleware at startup come from the local
`.nrepl.edn` and are harmless.

### Full suite, headless (before finishing a change)

```bash
npx shadow-cljs compile test && npx karma start test-environments/shadow-cljs-prod/karma.conf.js --single-run
```

~30s cold; faster if the shadow server is already running. Runs all ~260 tests
in ChromeHeadless. The `:test` build has `:warnings-as-errors`, so any compiler
warning (e.g. `:infer-warning` for interop on an unhinted local) fails it, as
in CI. The `:client` dev build only prints warnings in the watch output
(`:ignore-warnings` hides them from the browser HUD).

### Controlled input e2e (Playwright, Chromium)

`e2e/inputs.spec.js` types into the page `test/reagenttest/e2e/inputs.cljs`
(shadow-cljs `:e2e` build) with real, trusted input (keyboard, CDP IME
composition) to test `reagent.impl.input`. Known bugs are marked `test.fail`
with the issue link (the list reporter shows them as ✘ but counts them as
passed; they fail the run if they start passing).

```bash
npx playwright install chromium-headless-shell   # once
npm run test:e2e   # shadow-cljs release e2e && playwright test
```

CI runs them in the `e2e` job (`clojure.yml`); failure traces are uploaded
as the `playwright-test-results` artifact.

`npx playwright test` alone reuses the last build; `--repeat-each 20` checks
for flakiness. The page is served on port 8091; set `E2E_PORT` to run in
several checkouts at once. To try the page by hand, `npm run e2e:page` builds
and serves it on http://127.0.0.1:8091 (`PORT` overrides), or start `e2e-page`
from `.claude/launch.json` to serve the last build. Run the specs with another
`E2E_PORT` meanwhile.

### Benchmarks (browser page)

`npm run bench` builds the shadow-cljs `:bench` build (advanced compilation)
and serves the benchmark page on http://127.0.0.1:8092 (`PORT` overrides;
`bench-page` in `.claude/launch.json` serves the last build). Pick scenarios
and options, press Run; results show median/min/mean and ± margin of error.
"Save as baseline" (localStorage) lets a later build show the difference:
save, rebuild with the change, reload, run again.

Headless (agents): `npm run bench:build`, then `npm run bench:run -- '<opts
json>'` runs the last build in Playwright Chromium with GC between iterations
and prints a table. Options are those of `reagenttest.bench.page/run` (e.g.
`'{"groups":["table"],"iterations":30}'`); `--json` prints JSON, `--save FILE`
writes the results, `--baseline FILE` compares to saved ones.

Several checkouts share the machine, so benchmark runs and builds take turns
through a machine-wide lock (`bench/lock.sh`, `/tmp/reagent-bench.lock`,
`REAGENT_BENCH_LOCK` overrides; "Waiting for another benchmark build or
run…"). The npm scripts take it. Never run a benchmark or bench build without
it: no bare `node bench/run.mjs` or `shadow-cljs release bench`, and no Playwright
driver of your own; prefix such commands with `bench/lock.sh`. Needs `flock`
(util-linux); without it nothing is locked.

Scenarios live in `test/reagenttest/bench/`: `mount.cljs` (table of
cursor-derefing components, class and fn compiler; plain reactions
create/dispose and with changing deps), `args.cljs` (components with 1–8
arguments, mount and re-render; `.apply` is used from 7), `call_render.cljs`
(the render fn call alone: unrolled `.call` vs `.apply`, to check the cutoff
in `component/call-render`; these two aren't selected by default),
`as_element.cljs` and `diff.cljs` (the dep diff alone, indexOf vs Sets, to
check `linear-diff-max` in `ratom.cljs`); the page is `page.cljs`. Unmount
time includes Reagent's reaction disposal, which happens in a microtask after
React unmounts. Run-to-run noise is several percent: use enough iterations,
keep the tab in the foreground with DevTools closed, and start Chrome with
`--js-flags=--expose-gc` to run GC between iterations.
`reagenttest.bench.page.run(opts)` runs it from the console or a script.

To see where the time goes, `npm run bench:profile` builds it with `--debug`
(pseudo-names and a source map) and runs `bench/profile.mjs`: headless
Chromium, CDP sampling profiler around `run(opts)`. The build and the run
hold the benchmark lock together. It saves `target/bench/profile.cpuprofile`
(DevTools > Performance can load it) and prints self time per function and
the hottest lines, mapped back to the CLJS sources. `--focus REGEX` adds
inclusive time, callers and callees of the matching functions (names are
mangled: `wrap_render`, `core\$apply\$`). The sampling slows the run down
and skews the timings it prints: compare timings from runs without it. Run
opts go last as JSON:

```bash
npm run bench:profile -- --focus wrap_render '{"groups":["table"],"warmup":3,"iterations":10}'
```

To profile the last build again without rebuilding, use `bench/lock.sh node
bench/profile.mjs ...`; `node bench/profile.mjs --profile FILE` only
re-analyzes a saved profile and needs no lock. The `--debug` build stays in
`target/bench` (`bench:run` then runs it; same optimizations).

### All environments (CI-equivalent, slow)

`./run-tests.sh` runs every `test-environments/*/test.sh` (lein/cljsbuild with npm
and cljsjs, bundled, advanced compilation, shadow release). Only needed for changes
that could behave differently under advanced compilation or across build tools.

## Formatting

cljfmt with `.cljfmt.edn` (clojure-lsp reads the same file). The Claude hook in
`.claude/settings.json` runs it automatically after each Write/Edit. Manually
(`cljfmt.sh` only passes tracked files; `examples/*/` contain ignored build caches):

```bash
./cljfmt.sh check
./cljfmt.sh fix
```

Community style. When adding a macro with a body, add an `:extra-indents`
entry for it in `.cljfmt.edn` (fully qualified symbol; aliases and `:refer`
are resolved).

## Lint

```bash
./lint.sh
```

Lints `src test demo prerender bb` in one run, then each `examples/*/src` on
its own (several examples share the `example.core` namespace name, so linting
them together gives false "Unresolved var" warnings).

Should report no findings; keep it that way. CI pins the clj-kondo version
(`.github/workflows/clojure.yml`); an older local binary can report false positives.

`.clj-kondo/<group>/<artifact>/` are configs imported from libraries on the
classpath (clojure-lsp copies them, or `clj-kondo --lint <classpath>
--dependencies --copy-configs --skip-lint`). The ones the code here uses are
committed; don't edit or reformat them. The rest are listed in `.gitignore`:
those from libraries built into babashka, and the copy of Reagent's own export
(`src/clj-kondo/clj-kondo.exports`).

## Conventions

- Keep hot paths (template/hiccup parsing, `class-names`, ratom deref) allocation-light;
  performance matters here.
- Changes to public API need docstrings and a CHANGELOG entry.
