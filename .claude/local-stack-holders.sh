#!/bin/bash
# Prints the tree whose local compose stack is running, one directory per line, and
# leaves out the directory it is run from. The probe of `local compose stack` in
# .claude/mjolnir.yaml, which runs it from the root of the tree that is asking.
#
# Exit 0 with no output: no other tree has a stack up. Non-zero: Docker did not
# answer, so nothing is known. Never turn that into an empty answer.
#
# `docker compose up` reuses an unchanged container and keeps its old labels, so a
# postgres or admin-panel container may name a tree that is long done. core and
# messaging bind-mount files of their tree and are recreated, so they decide.
set -euo pipefail

here="$(pwd -P)"
running="$(docker ps \
    --filter 'name=^/?symptree-' \
    --filter 'label=com.docker.compose.project.working_dir' \
    --format '{{.Label "com.docker.compose.service"}}|{{.Label "com.docker.compose.project.working_dir"}}')"

deciding="$(awk -F'|' '$1 == "core" || $1 == "messaging"' <<<"$running")"
[ -n "$deciding" ] || deciding="$running"

cut -d'|' -f2- <<<"$deciding" | while IFS= read -r dir; do
    [ -n "$dir" ] || continue
    # A removed tree still holds the stack it left running, under its recorded path.
    tree="$(cd "$dir" 2>/dev/null && pwd -P || printf '%s' "$dir")"
    [ "$tree" = "$here" ] || printf '%s\n' "$tree"
done | sort -u
