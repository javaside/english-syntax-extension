#!/usr/bin/env bash
set -euo pipefail

drill() {
  cd "$(dirname "${BASH_SOURCE[0]}")"
  [[ -f compose.yaml ]] || { echo 'Missing isolated compose.yaml' >&2; exit 1; }
  [[ -z ${DOCKER_HOST-}${DOCKER_CONTEXT-}${COMPOSE_PROJECT_NAME-}${COMPOSE_FILE-}${DRILL_DIR-}${BUILDX_BUILDER-}${BUILDKIT_HOST-} ]] || exit 2
  socket=$(docker context inspect --format '{{.Endpoints.docker.Host}}')
  case "$socket" in
    unix:///var/run/docker.sock|"unix://$HOME/.docker/run/docker.sock") ;;
    *) echo 'Local Docker socket required' >&2; exit 2;;
  esac
  export DOCKER_HOST=$socket
  unset COMPOSE_PROFILES COMPOSE_ENV_FILES
  umask 077
  project=syntaxdrill$(openssl rand -hex 16)
  DRILL_DIR=$(mktemp -d "$PWD/.drill.XXXXXXXX")
  export DRILL_DIR
  trap 'rm -rf -- "$DRILL_DIR"' EXIT
  openssl rand -hex 32 | tr -d '\n' > "$DRILL_DIR/db"
  openssl rand -hex 32 | tr -d '\n' > "$DRILL_DIR/password"
  printf 'requirepass %s\n' "$(cat "$DRILL_DIR/password")" > "$DRILL_DIR/cache"
  # Compose file-backed secrets preserve host modes; parent stays 0700.
  chmod 444 "$DRILL_DIR"/{db,password,cache}
  dc config --quiet
  trap cleanup EXIT
  dc up --build --wait --wait-timeout 100
  "$1"
}

dc() { docker compose --env-file /dev/null -p "$project" -f compose.yaml "$@"; }
cleanup() {
  local rc=0
  dc down --volumes || rc=1
  if docker image inspect "$project-app:latest" >/dev/null 2>&1; then
    docker image rm "$project-app:latest" || rc=1
  fi
  rm -rf -- "$DRILL_DIR"
  return "$rc"
}
sql() { dc exec -T db psql -X -v ON_ERROR_STOP=1 -U drill -d "${2:-drill}" -Atc "$1"; }
seed() {
  sql "insert into accounts default values;
       insert into identities select 'email','test@example.invalid',id from accounts;
       insert into devices select gen_random_uuid(),public_id,'chrome','learning',now(),now()+interval '1 day',false,
       sha256('DrillCanary'::bytea),now()+interval '10 min',sha256('drill-refresh'::bytea) from accounts;"
}

closedByDefault() {
  local public_db_ports unbudgeted_dispatches logs
  for service in db redis app proxy probe; do
    public_db_ports=$(docker inspect -f '{{len .HostConfig.PortBindings}}' "$(dc ps -q "$service")")
    test "$public_db_ports" -eq 0
  done
  seed
  dc exec -T probe node --input-type=module <<'JS'
import assert from 'node:assert/strict';
import http from 'node:http';
const url='http://proxy:8080';
const hit=(path,options={})=>fetch(url+path,{signal:AbortSignal.timeout(5000),...options});
const secret='DrillCanary';
const res=await hit('/api/v1/ai/core',{method:'POST',headers:{Authorization:'Bearer '+secret,'Content-Type':'application/json','Idempotency-Key':crypto.randomUUID()},body:JSON.stringify({contract:1,templateVersion:21,payload:{sentences:[{sentenceId:'a',text:secret,tokens:[{id:0,text:secret,start:0,end:secret.length,leadingWhitespace:'',punctuation:false}]}]}})});
const failure=await res.json();
assert.equal(res.status,503,JSON.stringify(failure));
assert.equal(failure.code,'AI_PAUSED');
assert.equal(failure.dispatched,false);
assert.equal((await hit('/admin/login')).status,404);
assert.equal((await hit('/login/page?code='+secret)).status,200);
assert.equal((await hit('/api/v1/ai/core',{method:'POST',body:'a'.repeat(262145)})).status,413);
// Same proxy directives, synthetic upstream. Don't finish until the reader sees chunk one.
let finish, calls=0;
const server=http.createServer((req,res)=>{
  assert.equal(req.headers['x-forwarded-proto'],'https');
  assert.notEqual(req.headers['x-forwarded-for'],'spoof');
  assert.equal(req.headers.forwarded,undefined);
  res.writeHead(200,{'Content-Type':'text/event-stream','Cache-Control':'public, max-age=60'});
  res.write(`data: ${++calls}\n\n`); finish=()=>res.end();
});
await new Promise(resolve=>server.listen(9000,resolve));
for(const i of [1,2]) {
  const stream=await hit('/fixture',{headers:{Forwarded:'spoof','X-Forwarded-For':'spoof'}});
  const reader=stream.body.getReader();
  assert.equal(new TextDecoder().decode((await reader.read()).value),`data: ${i}\n\n`);
  finish(); assert.ok((await reader.read()).done);
}
server.close();
const statuses=await Promise.all(Array.from({length:24},async()=> (await hit('/health/live')).status));
assert.ok(statuses.includes(429));
JS
  unbudgeted_dispatches=$(sql 'select count(*) from quota_attempt')
  test "$unbudgeted_dispatches" -eq 0
  logs=$(dc logs --no-color proxy app db)
  [[ $logs == *'status=429'* && $logs != *DrillCanary* ]]
  route_test 200
  dc exec -T proxy sh -ec 'mv /etc/nginx/conf.d/official.conf /tmp/disabled; nginx -s reload'
  route_test 404
  echo 'closedByDefault OK: ports=0 attempts=0; stream, rate, logs and rollback checked'
}

route_test() {
  dc exec -T probe node --input-type=module - "$1" <<'JS'
import assert from 'node:assert/strict';
for(const host of ['legacy','direct']) assert.equal(await (await fetch(`http://${host}:8080/`)).text(),host);
for(let n=0;n<30;n++) {
  if((await fetch('http://proxy:8080/health/live',{headers:{Connection:'close'}})).status===Number(process.argv[2])) process.exit(0);
  await new Promise(resolve=>setTimeout(resolve,100));
}
process.exit(1);
JS
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
  [[ $# == 0 ]] || exit 2
  drill closedByDefault
fi
