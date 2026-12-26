#!/usr/bin/env bash
# Reproduces docs/evidence-gate.md §6.7 from nothing: a fresh PostgreSQL primary and streaming
# replica, the seven testbed tests, and the comparison over seeds 1-5. Writes
# target/postgres-testbed.md, which names the commit the numbers came from.
#
#   scripts/reproduce-pg-testbed.sh
#
# Needs Java 21, Maven, and PostgreSQL's server tools (initdb, pg_ctl, pg_basebackup) on PATH:
#   Mac:    brew install postgresql@16 && export PATH="$(brew --prefix postgresql@16)/bin:$PATH"
#   Ubuntu: sudo apt-get install postgresql-16 && export PATH=/usr/lib/postgresql/16/bin:$PATH
# Run it as an ordinary user, not root (PostgreSQL refuses to run as root).
#
# Optional: EVENTLENS_PG_SEEDS (default 1-5), EVENTLENS_PG_TURNS (default 200),
# MVN (default "mvn"), PG_TESTBED_DIR (default /tmp/eventlens-pg-testbed-repro).
# It takes about two minutes on a laptop. The decision tables should match the documented ones
# exactly; the replication-delay share and the check timings depend on the machine.
set -euo pipefail
cd "$(dirname "$0")/.."

for tool in initdb pg_ctl pg_basebackup java; do
  command -v "$tool" >/dev/null || { echo "$tool is not on PATH (see the top of this script)" >&2; exit 1; }
done
if [ "$(id -u)" = "0" ]; then
  echo "run this as an ordinary user: PostgreSQL refuses to run as root" >&2
  exit 1
fi

export PG_TESTBED_DIR="${PG_TESTBED_DIR:-/tmp/eventlens-pg-testbed-repro}"
export PG_PRIMARY_PORT="${PG_PRIMARY_PORT:-55432}"
export PG_REPLICA_PORT="${PG_REPLICA_PORT:-55433}"
MVN="${MVN:-mvn}"

scripts/pg-testbed.sh reset >/dev/null
scripts/pg-testbed.sh start
trap 'scripts/pg-testbed.sh stop >/dev/null' EXIT

export EVENTLENS_PG_PRIMARY="jdbc:postgresql://127.0.0.1:${PG_PRIMARY_PORT}/postgres?user=eventlens"
export EVENTLENS_PG_REPLICA="jdbc:postgresql://127.0.0.1:${PG_REPLICA_PORT}/postgres?user=eventlens"
export EVENTLENS_PG_SEEDS="${EVENTLENS_PG_SEEDS:-1-5}"

$MVN -B test -Dtest=PostgresTestbedTest
echo
cat target/postgres-testbed.md
