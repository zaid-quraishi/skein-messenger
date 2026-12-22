#!/bin/sh
# Two roles, two databases. `skein_app` owns the schema; `skein_worker` reads and writes rows
# and can never alter a table. `skein_test` is what the test suite rebuilds on every run.
set -eu

psql -v ON_ERROR_STOP=1 -v password="$POSTGRES_PASSWORD" --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
CREATE ROLE skein_worker WITH LOGIN PASSWORD :'password';

GRANT CONNECT ON DATABASE skein TO skein_worker;
GRANT USAGE ON SCHEMA public TO skein_worker;

ALTER DEFAULT PRIVILEGES FOR ROLE skein_app IN SCHEMA public
    GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO skein_worker;
ALTER DEFAULT PRIVILEGES FOR ROLE skein_app IN SCHEMA public
    GRANT USAGE, SELECT ON SEQUENCES TO skein_worker;

CREATE DATABASE skein_test OWNER skein_app;
SQL
