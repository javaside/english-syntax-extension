#!/usr/bin/env bash
set +x
set -euo pipefail
umask 077
cd "$(dirname "${BASH_SOURCE[0]}")/.."
[[ $# == 1 ]] || exit 2
case $1 in
  up)
    # Fail before accessing private files, Gradle or Docker. Never probe by HTTP.
    python3 -I -c '
import socket, sys
with socket.socket() as s:
    try: s.bind(("127.0.0.1", 18765))
    except OSError: sys.exit("127.0.0.1:18765 已占用或不可用（可能是 demo）。未停止或更改任何服务，请在端口空闲后重试。")'
    ;;
  configure|infra|stop) ;;
  *) echo 'bash deploy/real-local.sh configure | infra | up | stop' >&2; exit 2 ;;
esac

private=.real-local
[[ ! -L $private ]] || exit 2
mkdir -p "$private"
[[ -O $private ]] || exit 2
chmod 700 "$private"
for file in github db cache.conf idea.properties github.properties; do
  path=$private/$file
  [[ ! -L $path && ( ! -e $path || ( -f $path && -O $path ) ) ]] || exit 2
  if [[ -e $path ]]; then chmod 600 "$path"; fi
done
if [[ $1 == configure ]]; then
  [[ -t 0 ]] || exit 2
  read -rs -p 'GitHub OAuth App Client ID: ' client; printf '\n'
  read -rs -p 'GitHub OAuth App Client secret: ' secret; printf '\n'
  [[ $client =~ ^[a-zA-Z0-9._-]+$ && $secret =~ ^[a-zA-Z0-9._-]+$ ]] || exit 2
  tmp=$(mktemp "$private/github.XXXXXXXX")
  trap 'rm -f "$tmp"' EXIT
  printf 'login.github.id=%s\nlogin.github.secret=%s\n' "$client" "$secret" > "$tmp"
  mv "$tmp" "$private/github.properties"
  exit 0
fi

# Do not inherit OAuth, SMTP, provider or Spring overrides in build/compose.
clean=(env -i "PATH=$PATH" "HOME=$HOME" "JAVA_HOME=${JAVA_HOME-}")
sock="$HOME/.docker/run/docker.sock"
[[ -z ${DOCKER_HOST-}${DOCKER_CONTEXT-}${DOCKER_CONFIG-}${COMPOSE_PROJECT_NAME-}${COMPOSE_FILE-} ]] || exit 2
[[ $(uname -s) == Darwin && $EUID != 0 && -S $sock && -O $sock && ! -L $sock ]] || exit 2
[[ $("${clean[@]}" docker context show) == desktop-linux ]] || exit 2
[[ $("${clean[@]}" docker context inspect desktop-linux --format '{{.Endpoints.docker.Host}}') == "unix://$sock" ]] || exit 2
docker_local=("${clean[@]}" "DOCKER_HOST=unix://$sock" COMPOSE_DISABLE_ENV_FILE=1 docker)
[[ $("${docker_local[@]}" info --format '{{.OperatingSystem}}|{{.Name}}|{{.OSType}}|{{.Swarm.LocalNodeState}}') == 'Docker Desktop|docker-desktop|linux|inactive' ]] || exit 2
dc() { "${docker_local[@]}" compose --env-file /dev/null -p syntaxreallocal -f deploy/real-local.yaml "$@"; }
if [[ $1 == stop ]]; then dc stop; exit 0; fi

if [[ $1 == up ]]; then "${clean[@]}" ./gradlew --offline -p server bootJar; fi
if [[ ! -f $private/db ]]; then openssl rand -hex 32 > "$private/db"; fi
if [[ ! -f $private/cache.conf ]]; then
  password=$(openssl rand -hex 32)
  printf 'requirepass %s\n' "$password" > "$private/cache.conf"
fi
dbpass=$(<"$private/db")
cacheline=$(<"$private/cache.conf")
[[ $dbpass =~ ^[a-f0-9]{64}$ && $cacheline =~ ^requirepass\ [a-f0-9]{64}$ ]] || exit 2
tmp=$(mktemp "$private/idea.XXXXXXXX")
trap 'rm -f "$tmp"' EXIT
printf 'spring.datasource.password=%s\nspring.data.redis.password=%s\n' "$dbpass" "${cacheline#requirepass }" > "$tmp"
mv "$tmp" "$private/idea.properties"
dc up -d --wait --wait-timeout 100 --no-build --pull never
if [[ $1 == infra ]]; then exit 0; fi
# execve env only: never pass credentials via env(1) arguments or Compose.
exec python3 -I -c '
import os, re, sys
from pathlib import Path
root = Path(".real-local")
client = os.getenv("LOGIN_GITHUB_ID", "")
secret = os.getenv("LOGIN_GITHUB_SECRET", "")
if not client and not secret and not (root / "github.properties").exists() and (root / "github").is_file():
    fields = (root / "github").read_bytes().splitlines()
    if len(fields) != 2: sys.exit("请重新配置 GitHub 登录。")
    client, secret = (item.decode("ascii", "replace") for item in fields)
if client or secret:
    if not all(re.fullmatch(r"[a-zA-Z0-9._-]+", v) for v in (client, secret)):
        sys.exit("请同时配置有效的 Client ID 和 secret。")
env = {k:os.environ[k] for k in ("PATH", "HOME", "JAVA_HOME") if k in os.environ}
if client:
    env.update(LOGIN_GITHUB_ID=client, LOGIN_GITHUB_SECRET=secret)
env.update(SPRING_CONFIG_ADDITIONAL_LOCATION="optional:file:.real-local/github.properties",
           SPRING_DATASOURCE_PASSWORD=(root / "db").read_text().strip(),
           SPRING_DATA_REDIS_PASSWORD=(root / "cache.conf").read_text().split()[1])
os.execvpe("java", ["java", "-jar", "server/build/libs/syntax-server.jar",
                    "--spring.profiles.active=local", "--spring.config.location=classpath:/"], env)'
