#!/bin/sh
set -eu
. load-env.sh

exec php artisan schedule:work
