#!/bin/sh
# One-shot: local secrets, schema, demo data. Safe to run again.
set -eu

env_file=/run/skein/env

if [ ! -s "$env_file" ]; then
    {
        printf 'APP_KEY=base64:%s\n' "$(php -r 'echo base64_encode(random_bytes(32));')"
        printf 'REVERB_APP_ID=skein-local\n'
        printf 'REVERB_APP_KEY=%s\n' "$(php -r 'echo bin2hex(random_bytes(16));')"
        printf 'REVERB_APP_SECRET=%s\n' "$(php -r 'echo bin2hex(random_bytes(32));')"
    } > "$env_file"
fi
chown -R www-data:www-data /run/skein storage/app
chmod 600 "$env_file"

. load-env.sh

php artisan migrate --force
php artisan skein:seed-stickers
php artisan db:seed --force
chown -R www-data:www-data storage
