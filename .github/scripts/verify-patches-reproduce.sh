#!/usr/bin/env bash
# The .patch files are the source of truth: applyAllPatches turns them into the tree we
# build and ship. A patch that no longer reproduces from the applied sources means the
# next upstream sync will apply something nobody tested. Both build.yml and release.yml
# run this script on purpose - the two copies drifting apart is how release lost the
# check while build kept it.
set -euo pipefail

# --no-parallel is required: several rebuild tasks run `git add -A` in the same applied
# repositories, and in parallel they race on .git/index.lock.
# -x checkoutPaperRepo: the apply step already produced the upstream clone. Excluding it
# dodges a paperweight/Gradle 9 implicit-dependency validation error, the rebuild tasks
# read that clone without declaring the dependency.
./gradlew rebuildPaperApiPatches rebuildPaperCheckstylePatches \
  rebuildPaperCheckstyleConfigPatches :tuff-server:rebuildAllServerPatches \
  -x checkoutPaperRepo --no-parallel --stacktrace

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
