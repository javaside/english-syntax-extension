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
  bootstrap-unused)
    [[ -t 0 && -t 1 && -t 2 && -d .real-local && -f .real-local/db && -f .real-local/cache.conf ]] || exit 2
    python3 -I -c '
import socket
with socket.socket() as s: s.bind(("127.0.0.1",18765))'
    python3 -I deploy/local-master.py preflight </dev/null
    ;;
  web-proof)
    [[ -d .real-local && -f .real-local/db && -f .real-local/cache.conf ]] || exit 2
    python3 -I deploy/local-master.py preflight </dev/null
    ;;
  configure|infra|stop|code) ;;
  *) echo 'bash deploy/real-local.sh configure | code | infra | up | stop | bootstrap-unused' >&2; exit 2 ;;
esac

private=.real-local
[[ ! -L $private ]] || exit 2
if [[ $1 != web-proof ]]; then
  mkdir -p "$private"
  [[ -O $private ]] || exit 2
  chmod 700 "$private"
fi
if [[ $1 == code ]]; then
  [[ -t 0 && -t 1 && -t 2 ]] || exit 2
  exec python3 -I -c '
import fcntl, hashlib, os, secrets, sys, tempfile, time
from pathlib import Path
root=Path(".real-local")
lock=os.open(root,os.O_RDONLY)
fcntl.flock(lock,fcntl.LOCK_EX)
challenge=root/"challenge"
if challenge.is_symlink() or challenge.exists() and (not challenge.is_file() or challenge.stat().st_uid!=os.getuid() or challenge.stat().st_nlink!=1 or challenge.stat().st_mode & 0o077):
    sys.exit("请先检查私有目录内文件的权限和类型。")
def save(path,value):
    fd,name=tempfile.mkstemp(dir=root)
    try:
        with os.fdopen(fd,"w") as stream: stream.write(value)
        os.replace(name,path)
    finally:
        if os.path.exists(name): os.unlink(name)
code=secrets.token_hex(12)
save(challenge,str(int(time.time()))+":"+hashlib.sha256(code.encode()).hexdigest())
with open("/dev/tty","w") as tty: print("两分钟内仅可尝试一次，请勿分享：",code,file=tty)'
fi
for file in github db cache.conf idea.properties github.properties; do
  path=$private/$file
  [[ ! -L $path && ( ! -e $path || ( -f $path && -O $path ) ) ]] || exit 2
  if [[ $1 != web-proof && -e $path ]]; then chmod 600 "$path"; fi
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

if [[ $1 == up ]]; then "${clean[@]}" ./gradlew --offline -p syntax-api bootJar; fi
# Capture first: a failed Docker query must never look like an empty installation.
volumes=$("${docker_local[@]}" volume ls --format '{{.Name}}' --filter name=syntaxreallocal)
if [[ $1 == bootstrap-unused || $1 == web-proof ]]; then
  [[ $'\n'$volumes$'\n' == *$'\nsyntaxreallocal_postgres\n'* ]] || exit 2
  container=$(dc ps -q db)
  [[ $container =~ ^[a-f0-9]{64}$ ]] || exit 2
  [[ $("${docker_local[@]}" inspect --format '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}' "$container") == syntaxreallocal_postgres ]] || exit 2
  if [[ $1 == web-proof ]]; then
    [[ $("${docker_local[@]}" port "$container" 5432/tcp) == 127.0.0.1:19766 ]] || exit 2
    # Compare with the running application's actual JDBC backend, not just its URL.
    "${docker_local[@]}" exec "$container" psql -XqAtw -v ON_ERROR_STOP=1 -U syntax_real -d syntax_real -c 'select system_identifier from pg_catalog.pg_control_system()'
    exit 0
  fi
  echo '仅限已停应用并备份、从未配置或使用模型、策略或账本的本地安装。不得有已发主密钥或正式摘要密钥。'
  echo '仅允许曾生成但从未使用且已删除的临时 digest。已核对 IDEA、环境、历史配置和备份；有丢失、回滚或不确定请退出。'
  read -r -p '确认以上条件并首次发放两把密钥，输入 UNUSED-INSTALLATION：' answer
  [[ $answer == UNUSED-INSTALLATION ]] || exit 2
  # Pass the proof only after successful COMMIT. No Docker or SQL error can mean empty.
  proof=$("${docker_local[@]}" exec -i "$container" psql -XqAtw -v ON_ERROR_STOP=1 -U syntax_real -d syntax_real < deploy/bootstrap-unused-v15.sql)
  python3 -I deploy/local-master.py bootstrap "$answer" <<< "$proof"
  echo '首次发放完成，请分开安全备份密钥与数据库。'
  exit 0
fi
python3 -I deploy/local-master.py <<< "$volumes"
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
for name in ("MODELS_MASTER_KEY", "QUOTA_DIGEST_KEY", "LOCAL_CONSOLE_GITHUB_ID"):
    if name in os.environ:
        env[name] = os.environ[name]
if client:
    env.update(LOGIN_GITHUB_ID=client, LOGIN_GITHUB_SECRET=secret)
env.update(SPRING_CONFIG_ADDITIONAL_LOCATION="optional:file:.real-local/github.properties",
           SPRING_DATASOURCE_PASSWORD=(root / "db").read_text().strip(),
           SPRING_DATA_REDIS_PASSWORD=(root / "cache.conf").read_text().split()[1])
os.execvpe("java", ["java", "-jar", "syntax-api/build/libs/syntax-api.jar",
                    "--spring.profiles.active=local", "--spring.config.location=classpath:/"], env)'
