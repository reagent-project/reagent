#!/bin/sh
# Runs the command holding the machine-wide benchmark lock, shared by all
# checkouts, so benchmark runs and builds (npm run bench:run / bench:build)
# don't overlap. Nested calls (REAGENT_BENCH_LOCKED set) don't lock again.
lock="${REAGENT_BENCH_LOCK:-/tmp/reagent-bench.lock}"
if [ -n "$REAGENT_BENCH_LOCKED" ]; then
  exec "$@"
fi
if ! command -v flock >/dev/null 2>&1; then
  echo "flock not found: not locking" >&2
  exec "$@"
fi
export REAGENT_BENCH_LOCKED=1
# The command inherits fd 9, which holds the lock until it exits.
exec 9>>"$lock"
if ! flock -n -x 9; then
  echo "Waiting for another benchmark build or run ($lock)…" >&2
  flock -x 9
fi
exec "$@"
