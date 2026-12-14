#!/bin/sh
# Run by Patroni once, on the node that bootstraps the cluster: what the official image's entrypoint does for the
# default topology (POSTGRES_DB=ticket, then deploy/postgres/init.sql with the role passwords from the environment).
set -eu
psql -v ON_ERROR_STOP=1 -U postgres -d postgres -c 'CREATE DATABASE ticket'
psql -v ON_ERROR_STOP=1 -U postgres -d ticket -f /docker-entrypoint-initdb.d/init.sql
