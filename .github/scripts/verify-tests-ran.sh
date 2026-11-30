#!/usr/bin/env bash
# A green build with zero executed tests is not green. Every module that ships or that
# gates what ships has to show fresh JUnit results of its own.
# tuff-checkstyle is in the list on purpose: it is the rule set every other module is
# linted with, so its own tests breaking must break the build.
set -euo pipefail

modules="tuff-compute tuff-api tuff-server tuff-threads tuff-parity tuff-checkstyle"

for module in $modules; do
  results="$module/build/test-results/test"
  if ! ls "$results"/*.xml >/dev/null 2>&1; then
    echo "::error::no JUnit results under $results - $module tests did not run" >&2
    exit 1
  fi
  cases=$(cat "$results"/*.xml | grep -c '<testcase ' || true)
  echo "$module test cases: $cases"
  if [ "${cases:-0}" -eq 0 ]; then
    echo "::error::$module reported zero test cases - the suite did not execute" >&2
    exit 1
  fi
done

echo "test gate ok: every gated module reported executed tests"
