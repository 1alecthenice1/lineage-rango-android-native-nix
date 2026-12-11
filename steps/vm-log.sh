#!/usr/bin/env bash
# Look into the running build VM's log without attaching to tmux.
#   ./steps/vm-log.sh PATTERN          lines of /src/build.log matching an extended regex
#   ./steps/vm-log.sh --section A B    the part between two "=== … A" and "=== … B" step lines
#   ./steps/vm-log.sh --early          the early cache save (/src/cache-early.log, vm/early-cache.sh)
set -uo pipefail
. "$(dirname "$0")/lib.sh"
ip=$(vm_ip) || fail "no VM"
if [ "${1:-}" = --early ]; then
  vm_ssh "cat /src/cache-early.log 2>/dev/null || echo '(no early cache save on this run)'"
elif [ "${1:-}" = --section ]; then
  vm_ssh "sed -n '/^=== .*$2/,/^=== .*$3/p' /src/build.log"
else
  vm_ssh "grep -E $(printf %q "${1:?pattern}") /src/build.log | tail -200"
fi
