# Sourced by every entrypoint: the secrets `setup.sh` generated, unless the environment
# already names them.
if [ -z "${APP_KEY:-}" ] && [ -r /run/skein/env ]; then
    set -a
    . /run/skein/env
    set +a
fi
