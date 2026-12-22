#!/bin/sh
set -eu
. load-env.sh

# All four queues in one worker command.
exec php artisan queue:work redis \
    --queue=fanout,push,mail,default \
    --tries=3 \
    --backoff=5,30,120 \
    --max-time=3600 \
    --max-jobs=1000 \
    --memory=192 \
    --sleep=1
