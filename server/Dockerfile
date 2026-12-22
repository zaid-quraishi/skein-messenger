# syntax=docker/dockerfile:1
#
# One image, four roles: php-fpm with nginx, the websocket server, the queue worker and the
# scheduler, chosen by the container command.
#
# Extensions worth a word:
#   uv     Reverb's event loop. Without it ReactPHP falls back to stream_select(), which stops
#          at about 1024 sockets, silently.
#   gd     Decodes, orients and re-encodes every uploaded image. The re-encode is what removes
#          the GPS position and camera serial from a photograph.
#   exif   Reads the orientation tag, and lets the tests prove that nothing else survived.
#
# The web client is built in its own stage, so a type error fails the image build.
FROM node:24-alpine AS web
WORKDIR /web
COPY web/package.json web/package-lock.json ./
RUN npm ci
COPY web/ ./
RUN npm run build

FROM php:8.4-fpm-alpine AS base

# The four gd libraries are `-dev` packages and are deliberately NOT removed with $PHPIZE_DEPS
# below: apk's `-dev` package depends on the runtime library, so keeping them is what keeps
# libpng/libjpeg/freetype/libwebp on the image after the build tools go -- the same treatment
# postgresql-dev, libuv-dev and icu-dev already get here.
#
# `docker-php-ext-configure gd` has to run before `docker-php-ext-install gd`, and each --with
# flag is a decode format that is silently unsupported without it: no --with-jpeg means every
# JPEG upload fails at decode on an image whose `php -m` still says `gd`.
RUN apk add --no-cache \
        postgresql-dev \
        libuv-dev \
        icu-dev \
        libpng-dev \
        libjpeg-turbo-dev \
        freetype-dev \
        libwebp-dev \
        linux-headers \
        nginx \
        supervisor \
        curl \
        su-exec \
        $PHPIZE_DEPS \
    && docker-php-ext-configure gd --with-jpeg --with-freetype --with-webp \
    && docker-php-ext-install -j"$(nproc)" \
        pdo_pgsql \
        pcntl \
        posix \
        intl \
        opcache \
        gd \
        exif \
    && pecl install uv-beta \
    && docker-php-ext-enable uv \
    && apk del $PHPIZE_DEPS \
    && rm -rf /tmp/pear

COPY --from=composer:2 /usr/bin/composer /usr/bin/composer

WORKDIR /app

# The build context is the REPOSITORY ROOT, not server/, because the container configuration
# in ops/ has to reach the image and a context cannot escape upwards. Build it as.
#
#     docker build -f server/Dockerfile -t skein:<sha> .
#
# .dockerignore at the root is what keeps android/ and the vendor tree out.
COPY server/composer.json server/composer.lock ./
RUN composer install \
        --no-dev \
        --no-scripts \
        --no-autoloader \
        --prefer-dist \
        --no-interaction

COPY server/ .

# The built web client, from its own stage above. After `COPY server/ .` so the (gitignored,
# usually absent) local public/app can never shadow the stage's output; rolling the image back
# rolls the bundle back atomically with the server.
COPY --from=web /server/public/app ./public/app

RUN composer dump-autoload --optimize --no-dev --classmap-authoritative \
    && php artisan package:discover --ansi

# `php artisan config:cache` is deliberately NOT run at build time: the config would bake in
# build-time env values.

# The build's own assertion that every extension survived. `grep -qx` is an exact whole-line
# match, so a partially-built `gd` that reports itself under a different name does not pass on
# a substring. A lost extension fails HERE, where the log says which one, rather than at the
# first upload in production.
RUN php -m | grep -qx uv \
    && php -m | grep -qx pcntl \
    && php -m | grep -qx posix \
    && php -m | grep -qx gd \
    && php -m | grep -qx exif

# nginx + php-fpm + supervisord in one image. The reverb, worker and scheduler containers run
# the same image with a different entrypoint and never start nginx, so the extra ~2 MB is the
# price of not maintaining four images of the same vendor tree.
COPY ops/php/opcache.ini ops/php/skein.ini /usr/local/etc/php/conf.d/
COPY ops/php/www.conf /usr/local/etc/php-fpm.d/zz-skein.conf
COPY ops/nginx/default.conf /etc/nginx/http.d/default.conf
COPY ops/supervisor/supervisord.conf /etc/supervisor/supervisord.conf
COPY ops/entrypoint/ /usr/local/bin/

RUN chmod +x /usr/local/bin/*.sh \
    && rm -f /etc/nginx/http.d/default.conf.apk-new \
    && mkdir -p /var/lib/nginx/tmp /run/nginx storage/framework/cache \
                storage/framework/sessions storage/framework/views storage/logs \
    && chown -R www-data:www-data storage bootstrap/cache /run/nginx

# /var/lib/nginx is deliberately NOT chowned above. The nginx apk package already ships it
# (and its 0700 .../tmp) owned by nginx:nginx -- the exact user nginx.conf's `user nginx;`
# forks WORKER processes as, and workers are what need to write there: any request body nginx
# buffers to disk (every upload whose size exceeds client_body_buffer_size, so effectively
# every photo or GIF the app accepts) spills into a temp file under /var/lib/nginx/tmp.

EXPOSE 8080

# Checks Postgres and Redis and deliberately NOT Reverb or FCM: a health check that fails on a
# downstream outage makes the orchestrator restart a container that is fine, converting a
# partial outage into a full one.
HEALTHCHECK --interval=20s --timeout=5s --start-period=30s --retries=3 \
    CMD curl -fsS http://127.0.0.1:8080/up || exit 1

CMD ["app.sh"]
