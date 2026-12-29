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
  configure|infra|stop|official|code) ;;
  *) echo 'bash deploy/real-local.sh configure | official | code | infra | up | stop' >&2; exit 2 ;;
esac

private=.real-local
[[ ! -L $private ]] || exit 2
mkdir -p "$private"
[[ -O $private ]] || exit 2
chmod 700 "$private"
if [[ $1 == official || $1 == code ]]; then
  [[ -t 0 && -t 1 && -t 2 ]] || exit 2
  exec python3 -I -c '
import base64, fcntl, getpass, hashlib, os, re, secrets, sys, tempfile, time, warnings
from pathlib import Path
warnings.simplefilter("error", getpass.GetPassWarning)
root=Path(".real-local")
lock=os.open(root,os.O_RDONLY)
fcntl.flock(lock,fcntl.LOCK_EX)
config=root/"official.properties"
challenge=root/"challenge"
for path in (config,challenge):
    if path.is_symlink() or path.exists() and (not path.is_file() or path.stat().st_uid!=os.getuid() or path.stat().st_nlink!=1 or path.stat().st_mode & 0o077):
        sys.exit("请先检查私有目录内文件的权限和类型。")
def save(path,value):
    fd,name=tempfile.mkstemp(dir=root)
    try:
        with os.fdopen(fd,"w") as stream: stream.write(value)
        os.replace(name,path)
    finally:
        if os.path.exists(name): os.unlink(name)
if sys.argv[1]=="code":
    if not config.exists(): sys.exit("请先执行 official 并重启应用。")
    code=secrets.token_hex(12)
    save(challenge,str(int(time.time()))+":"+hashlib.sha256(code.encode()).hexdigest())
    with open("/dev/tty","w") as tty: print("两分钟内仅可尝试一次，请勿分享：",code,file=tty)
    sys.exit(0)
print("轮换前先暂停服务；重启沿用原预算和启停状态。仅适用于 DeepSeek Flash 峰值输入 2 / 输出 8 元每百万。",flush=True)
user=getpass.getpass("账号页的 GitHub 数字 ID: ")
if not re.fullmatch(r"[1-9][0-9]{0,19}",user): sys.exit("请输入有效数字 ID。")
key=getpass.getpass("DeepSeek API Key: ")
if not re.fullmatch(r"[A-Za-z0-9._-]{1,512}",key): sys.exit("格式错误，未更改配置。")
if config.exists():
    found=re.findall(rb"^quota\.digest-key=([A-Za-z0-9+/]{43}=)$",config.read_bytes(),re.M)
    if len(found)!=1: sys.exit("无法沿用账本摘要，请从备份恢复。")
    digest=found[0].decode()
else: digest=base64.b64encode(secrets.token_bytes(32)).decode()
save(config,f"local-console.github-id={user}\nquota.digest-key={digest}\nquota.limits=60,120,120,4,8,8\nofficial.enabled=true\nofficial.model=deepseek-flash\nofficial.pricing=peak-2-8\nofficial.api-key={key}\n")
challenge.unlink(missing_ok=True)
print("已保存。重启应用，以指定 GitHub 账号登录后进入本机控制台。")' "$1"
fi
for file in github db cache.conf idea.properties github.properties official.properties; do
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

if [[ $1 == up ]]; then "${clean[@]}" ./gradlew --offline -p syntax-api bootJar; fi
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
os.execvpe("java", ["java", "-jar", "syntax-api/build/libs/syntax-api.jar",
                    "--spring.profiles.active=local", "--spring.config.location=classpath:/"], env)'
