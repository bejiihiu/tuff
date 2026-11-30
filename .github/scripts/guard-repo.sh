#!/usr/bin/env bash
# Cheap static guards for a direct push to ver/26.3.x. build.yml ignores that branch
# on purpose (a full apply + build is ~20 min), so this checks the committed patch
# invariants in a couple of seconds instead. Needs no gradle and no network.
set -euo pipefail

CHECKSTYLE_PATCH="tuff-server/paper-patches/files/.checkstyle/checkstyle.xml.patch"

fail() {
  echo "::error::$*" >&2
  exit 1
}

# A Folia file that landed under the old folia-* name silently never applies.
stray=$(git ls-files -- 'folia-*')
[ -z "$stray" ] || fail "stray upstream paths: ${stray//$'\n'/ }. Move them into the matching tuff-* directory."

[ -f "$CHECKSTYLE_PATCH" ] || fail "$CHECKSTYLE_PATCH is gone - the checkstyle exclusion for the decompiled NMS tree is missing."

grep -qF -e 'value="[\\/](paper|folia|tuff)-server[\\/]src[\\/]minecraft[\\/]"' "$CHECKSTYLE_PATCH" \
  || fail "$CHECKSTYLE_PATCH no longer excludes tuff-server/src/minecraft (the 4d4253a incident). The fileNamePattern must keep the tuff alternative: (paper|folia|tuff)-server/src/minecraft."

grep -qxF '/tuff-server/src/minecraft' .gitignore \
  || fail ".gitignore must keep ignoring /tuff-server/src/minecraft - otherwise applyAllPatches can leak the decompiled NMS tree into a commit."

expect_one_in_patches() {
  local pattern="$1" what="$2" hits=0 files="" f
  while IFS= read -r f; do
    [ -n "$f" ] || continue
    # count only ADDED lines: a new patch that merely quotes an existing hook in its
    # context must not look like a second owner of that seam.
    if awk -v p="$pattern" '/^\+/ && index($0, p) { found = 1 } END { exit !found }' "$f"; then
      hits=$((hits + 1))
      files="$files $f"
    fi
  done < <(find tuff-server/paper-patches tuff-server/minecraft-patches -type f -name '*.patch' 2>/dev/null)
  [ "$hits" -eq 1 ] || fail "$what: expected '$pattern' added by exactly one patch, found $hits. Files: ${files:-none}"
}

expect_one_in_patches 'ComputeBootstrap.start()' 'compute start hook'
expect_one_in_patches 'ComputeBootstrap.applyRegionBudget()' 'region budget hook'
expect_one_in_patches 'ComputeBootstrap.stop()' 'compute stop hook'
expect_one_in_patches 'COMMANDS.put("tuff"' 'tuff command'

PAPER_FEATURES="tuff-server/paper-patches/features"
MINECRAFT_FEATURES="tuff-server/minecraft-patches/features"

features_in() {
  ls "$1" | grep -E '^[0-9]{4}-.*\.patch$' | sort || true
}

# Our patches are the NNNN-Tuff-* feature patches. Everything else in the directory
# is upstream. The guard checks the invariant, not frozen numbers: upstream appends
# new numbers every merge, so "0016 is last" rots the moment the next sync lands.
is_ours() {
  case "$1" in
    [0-9][0-9][0-9][0-9]-Tuff-*) return 0 ;;
    *) return 1 ;;
  esac
}

# Every Tuff patch must sort after the highest upstream (non-Tuff) patch. If it does
# not, our hunks interleave with upstream ones and the stack applies in the wrong
# order. Failing on the offending file, not on a number, is the point.
expect_our_patches_last() {
  local dir="$1" list last upstream upnum patch num ours=0 offender=""

  list=$(features_in "$dir")
  [ -n "$list" ] || fail "$dir: no numbered feature patches found - the directory layout changed."

  upstream=$(printf '%s\n' "$list" | grep -vE '^[0-9]{4}-Tuff-' | tail -n 1 || true)
  upnum=""
  [ -z "$upstream" ] || upnum=${upstream%%-*}

  while IFS= read -r patch; do
    [ -n "$patch" ] || continue
    is_ours "$patch" || continue
    ours=$((ours + 1))
    num=${patch%%-*}
    # 10# keeps 0009 from being read as an invalid octal literal
    if [ -z "$offender" ] && [ -n "$upnum" ] && [ "$((10#$num))" -lt "$((10#$upnum))" ]; then
      offender="$patch"
    fi
  done <<EOF
$list
EOF

  [ "$ours" -gt 0 ] || fail "$dir: no Tuff-* feature patches found - the name prefix changed and this guard is blind."

  if [ -n "$offender" ]; then
    fail "$dir: '$offender' sorts below the highest upstream patch '$upstream'. Our Tuff patches must all go after the upstream set - renumber above it instead of inserting below."
  fi

  # The last patch being ours is the visible proof of the invariant.
  last=$(printf '%s\n' "$list" | tail -n 1)
  is_ours "$last" \
    || fail "$dir: the highest numbered patch is '$last', not one of our Tuff patches. Our patches always go after the upstream set."
}

expect_our_patches_last "$PAPER_FEATURES"
expect_our_patches_last "$MINECRAFT_FEATURES"

# The lifecycle patch must sit directly under the region-hooks patch. Find them by
# their file-name titles, not their numbers, so a renumber does not hide a split.
find_patch_by_title() {
  local dir="$1" title="$2" hits
  hits=$(features_in "$dir" | grep -F -- "$title" || true)
  [ -n "$hits" ] || fail "$dir: no patch title contains '$title' - it was renamed or merged into another patch."
  [ "$(printf '%s\n' "$hits" | wc -l | tr -d ' ')" -eq 1 ] \
    || fail "$dir: '$title' matches more than one patch: ${hits//$'\n'/ }."
  printf '%s\n' "$hits"
}

line_of() {
  features_in "$1" | grep -n -x -F -- "$2" | head -n 1 | cut -d: -f1
}

LIFECYCLE_TITLE='Tuff-drive-the-compute-engine-lifecycle.patch'
HOOKS_TITLE='Tuff-hook-region-ticks-for-accounting-and-Kairos.patch'

lifecycle=$(find_patch_by_title "$MINECRAFT_FEATURES" "$LIFECYCLE_TITLE")
hooks=$(find_patch_by_title "$MINECRAFT_FEATURES" "$HOOKS_TITLE")

lifecycle_line=$(line_of "$MINECRAFT_FEATURES" "$lifecycle")
hooks_line=$(line_of "$MINECRAFT_FEATURES" "$hooks")

[ "$((hooks_line))" -eq "$((lifecycle_line + 1))" ] \
  || fail "$MINECRAFT_FEATURES: '$lifecycle' must sit directly under '$hooks' (position $lifecycle_line vs $hooks_line). An upstream patch landing between them would split one change set across two patches."

# Our added lines, searched across every Tuff patch instead of a hardcoded number.
# A seam that moves to a sibling Tuff patch is still ours; a seam that vanishes is
# the failure this catches.
our_patch_paths() {
  local dir
  for dir in "$PAPER_FEATURES" "$MINECRAFT_FEATURES"; do
    features_in "$dir" | grep -E '^[0-9]{4}-Tuff-' | sed "s#^#$dir/#" || true
  done
}

OUR_ADDED=$(
  our_patch_paths | while IFS= read -r patch; do
    [ -n "$patch" ] || continue
    grep -E '^\+' "$patch" || true
  done
)

# The seams the region-hooks patch owns are load bearing: the tick observer call is
# the only source of per-body lag, the catch up limit is a bounded write off that
# must be consumed, and the region bridge wrap is what makes a tick body visible to
# the thread layer.
expect_our_seam() {
  local needle="$1" what="$2"
  case "$OUR_ADDED" in
    *"$needle"*) ;;
    *) fail "our Tuff patches no longer add the $what seam ('$needle'). The applied guard checks it again, but losing it here means a Tuff patch was rebuilt wrong." ;;
  esac
}

expect_our_seam 'TickObservers.observer()' 'tick observer call'
expect_our_seam 'final long writeOff = this.writeOffLimit;' 'catch up limit read'
expect_our_seam 'this.writeOffLimit = 0L;' 'catch up limit clear'
expect_our_seam 'RegionThreads.wrapBody(run)' 'region bridge wrap'

echo "static patch guards ok: no stray folia-*, 4 hooks in exactly one patch, checkstyle + gitignore invariants, every Tuff patch sorted after upstream in paper and minecraft, lifecycle directly under the region hooks, all tick/region seams present"
