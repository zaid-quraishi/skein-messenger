#!/bin/sh
set -eu
. load-env.sh

# Cached here rather than in the image, which would bake in build-time values.
php artisan config:cache
php artisan route:cache
php artisan event:cache

# Hand the shared logs volume back to www-data. php-fpm appends as www-data, so a log file
# owned by root is a file no request can log to: the request 500s and the reason is lost with
# it. reverb, worker and scheduler run as www-data (docker-compose.yml); this repairs anything
# a root process made before that, or since, through a `docker exec`.
chown -R www-data:www-data storage/logs

exec supervisord -c /etc/supervisor/supervisord.conf
