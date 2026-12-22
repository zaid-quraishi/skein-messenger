#!/bin/sh
# `docker compose run --rm server-tests`: the server's test suites, in this image, against this
# stack's Postgres and Redis. Works on a copy, so nothing is written into the checkout.
# With arguments it runs `php artisan test <arguments>` instead of everything.
set -eu

mkdir -p /work
cd /repo
tar -cf - --exclude=.git --exclude=node_modules --exclude=./server/vendor --exclude=./server/.env \
    --exclude=build --exclude=.gradle . | tar -xf - -C /work
cp -r /app/public/app /work/server/public/app

cd /work/server
composer install --no-interaction --no-progress --quiet
cp .env.example .env
php artisan key:generate --quiet

if [ $# -gt 0 ]; then
    exec php artisan test "$@"
fi
php artisan test --parallel
php artisan test --testsuite=Concurrency
