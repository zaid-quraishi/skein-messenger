#!/bin/sh
set -eu
. load-env.sh

php artisan skein:reset-socket-presence

php artisan skein:loop-report

exec php artisan reverb:start --host="${REVERB_SERVER_HOST:-0.0.0.0}" --port="${REVERB_SERVER_PORT:-8080}"
