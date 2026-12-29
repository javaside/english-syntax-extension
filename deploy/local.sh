#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
case ${1-} in
  up) [[ $# == 2 && $2 =~ ^[a-p]{32}$ ]] || exit 2; export DEMO_ID=$2 ;;
  status|stop) [[ $# == 1 ]] || exit 2; unset DEMO_ID ;;
  *) echo 'local.sh up <extension-id> | status | stop' >&2; exit 2 ;;
esac
# Pin the endpoint before the first daemon operation (as in deploy/check.sh).
[[ -z ${DOCKER_HOST-}${DOCKER_CONTEXT-}${DOCKER_CONFIG-}${DOCKER_TLS_VERIFY-}${DOCKER_CERT_PATH-}${COMPOSE_PROJECT_NAME-}${COMPOSE_FILE-}${BUILDX_BUILDER-}${BUILDKIT_HOST-} ]] || exit 2
sock="$HOME/.docker/run/docker.sock"
[[ $(uname -s) == Darwin && $EUID != 0 && -S $sock && -O $sock && ! -L $sock ]] || exit 2
[[ $(docker context show) == desktop-linux ]] || exit 2
[[ $(docker context inspect desktop-linux --format '{{.Endpoints.docker.Host}}') == "unix://$sock" ]] || exit 2
export DOCKER_HOST="unix://$sock"
[[ $(docker info --format '{{.OperatingSystem}}|{{.Name}}|{{.OSType}}|{{.Swarm.LocalNodeState}}') == 'Docker Desktop|docker-desktop|linux|inactive' ]] || exit 2
unset COMPOSE_PROFILES COMPOSE_ENV_FILES COMPOSE_REMOVE_ORPHANS
export COMPOSE_DISABLE_ENV_FILE=1
dc() { docker compose --env-file /dev/null -p syntaxofficiallocal -f deploy/local.yaml "$@"; }
case $1 in
  up)
    ./gradlew --offline -p syntax-api localRuntime
    dc up -d --wait --wait-timeout 110 --no-build --pull never --force-recreate
    ;;
  status) dc ps -a ;;
  stop) dc stop ;;
esac
