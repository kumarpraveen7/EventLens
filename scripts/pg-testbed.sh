#!/usr/bin/env bash
# A PostgreSQL primary and one streaming replica on localhost, for PostgresTestbedTest.
#
#   scripts/pg-testbed.sh start   # primary on 55432, replica on 55433, data in /tmp/eventlens-pg-testbed
#   scripts/pg-testbed.sh stop
#   scripts/pg-testbed.sh reset   # stop and delete the data
#
# The data lives outside the project, so `mvn clean` doesn't delete a running database.
#
# Needs PostgreSQL's server tools (initdb, pg_ctl, pg_basebackup) on PATH, e.g. Homebrew's
# postgresql@16 on a Mac (`brew install postgresql@16`, then
# `export PATH="$(brew --prefix postgresql@16)/bin:$PATH"`). Don't
# run it as root: PostgreSQL refuses. Everything is local (listening on 127.0.0.1 only), trust
# authentication, throwaway data. Then run:
#
#   EVENTLENS_PG_PRIMARY='jdbc:postgresql://127.0.0.1:55432/postgres?user=eventlens' \
#   EVENTLENS_PG_REPLICA='jdbc:postgresql://127.0.0.1:55433/postgres?user=eventlens' \
#   mvn test -Dtest=PostgresTestbedTest            # writes target/postgres-testbed.md
#
# EVENTLENS_PG_SEEDS ("1-5" or "1,3,7"; default 1) and EVENTLENS_PG_TURNS (default 200) set the
# comparison's run. scripts/reproduce-pg-testbed.sh does all of this from a fresh cluster.
set -euo pipefail
DIR="${PG_TESTBED_DIR:-/tmp/eventlens-pg-testbed}"
PRIMARY_PORT="${PG_PRIMARY_PORT:-55432}"
REPLICA_PORT="${PG_REPLICA_PORT:-55433}"

case "${1:-}" in
  start)
    mkdir -p "$DIR"
    if [ ! -d "$DIR/primary" ]; then
      initdb -D "$DIR/primary" -U eventlens --auth=trust >/dev/null
      cat >> "$DIR/primary/postgresql.conf" <<CONF
listen_addresses = '127.0.0.1'
port = $PRIMARY_PORT
wal_level = replica
max_wal_senders = 4
hot_standby = on
unix_socket_directories = '$DIR'
CONF
      echo "host replication eventlens 127.0.0.1/32 trust" >> "$DIR/primary/pg_hba.conf"
    fi
    pg_ctl -D "$DIR/primary" -l "$DIR/primary.log" -w start >/dev/null
    if [ ! -d "$DIR/replica" ]; then
      pg_basebackup -h 127.0.0.1 -p "$PRIMARY_PORT" -U eventlens -D "$DIR/replica" -R -X stream >/dev/null
      sed -i.bak "s/^port = .*/port = $REPLICA_PORT/" "$DIR/replica/postgresql.conf"
    fi
    pg_ctl -D "$DIR/replica" -l "$DIR/replica.log" -w start >/dev/null
    echo "primary 127.0.0.1:$PRIMARY_PORT, replica 127.0.0.1:$REPLICA_PORT (data in $DIR)"
    ;;
  stop)
    pg_ctl -D "$DIR/replica" -w stop >/dev/null 2>&1 || true
    pg_ctl -D "$DIR/primary" -w stop >/dev/null 2>&1 || true
    echo "stopped"
    ;;
  reset)
    pg_ctl -D "$DIR/replica" -w stop >/dev/null 2>&1 || true
    pg_ctl -D "$DIR/primary" -w stop >/dev/null 2>&1 || true
    rm -rf "$DIR"
    echo "stopped and deleted $DIR"
    ;;
  *)
    echo "usage: $0 start|stop|reset" >&2
    exit 2
    ;;
esac
