#!/bin/sh
# `docker compose exec app artisan.sh <command>`: artisan with the generated secrets loaded,
# as the user php-fpm runs as.
set -eu
. load-env.sh

exec su-exec www-data php artisan "$@"
