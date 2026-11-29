#!/usr/bin/env bash
# The .patch files are the source of truth: applyAllPatches turns them into the tree we
# build and ship. A patch that no longer reproduces from the applied sources means the
# next upstream sync will apply something nobody tested. Both build.yml and release.yml
# run this script on purpose - the two copies drifting apart is how release lost the
# check while build kept it.
set -euo pipefail

# One gradle invocation per repository family. The root project and the
# tuff-checkstyle composite both write patch files with `git add -A` in their own
# checkout; in one invocation Gradle schedules those tasks across builds and they race
# on the root .git/index.lock (seen on CI as "Unable to create index.lock: File exists").
# --no-parallel then only has to serialize the tasks inside one build.
# -x checkoutPaperRepo: the apply step already produced the upstream clone. Excluding it
# dodges a paperweight/Gradle 9 implicit-dependency validation error, the rebuild tasks
# read that clone without declaring the dependency.
run_rebuild() {
  ./gradlew "$@" -x checkoutPaperRepo --no-parallel --stacktrace
}

# A lock from an earlier step (or from a killed git) must not make this step lie about
# reproducibility: wait briefly for a live writer, then refuse instead of deleting it.
for _ in $(seq 1 12); do
  [ -e .git/index.lock ] || break
  sleep 5
done
if [ -e .git/index.lock ]; then
  echo "::error::.git/index.lock is still held after 60s; another git process is running in this checkout"
  exit 1
fi

run_rebuild rebuildPaperApiPatches rebuildPaperCheckstylePatches
run_rebuild rebuildPaperCheckstyleConfigPatches
run_rebuild :tuff-server:rebuildAllServerPatches

dirs="tuff-api/paper-patches tuff-server/paper-patches tuff-server/minecraft-patches tuff-checkstyle"
dirty=$(git status --porcelain -- $dirs)
if [ -n "$dirty" ]; then
  echo "::error::rebuilding the patch set changed it - applied sources and .patch files disagree"
  printf '%s\n' "$dirty"
  git --no-pager diff --stat -- $dirs
  git --no-pager diff -- $dirs | head -200
  exit 1
fi
echo "patches are reproducible from the applied sources"
