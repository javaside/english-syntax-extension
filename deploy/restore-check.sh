#!/usr/bin/env bash
set -euo pipefail
[[ $# == 0 ]] || exit 2
source "$(dirname "$0")/check.sh"

# Only disposable fixtures: memory-buffered authenticated archives, never plaintext files.
crypt() {
  node --input-type=module -e '
    import fs from "node:fs";
    import {createCipheriv, createDecipheriv,randomBytes} from "node:crypto";
    const [op,name]=process.argv.slice(1), dir=process.env.DRILL_DIR;
    const store=dir+"/archives/", file=store+name+".gcm";
    const key=fs.readFileSync(dir+"/key");
    if(op==="seal") {
      const iv=randomBytes(12), c=createCipheriv("aes-256-gcm",key,iv);
      c.setAAD(Buffer.from(name));
      const bytes=Buffer.concat([iv,c.update(fs.readFileSync(0)),c.final(),c.getAuthTag()]);
      fs.writeFileSync(file,bytes,{flag:"wx"});
      for(const entry of fs.readdirSync(store)) {
        if(entry.endsWith(".gcm") && fs.statSync(store+entry).mtimeMs<=Date.now()-30*86400000)
          fs.unlinkSync(store+entry);
      }
    } else {
      const bytes=fs.readFileSync(file), c=createDecipheriv("aes-256-gcm",key,bytes.subarray(0,12));
      c.setAAD(Buffer.from(name)); c.setAuthTag(bytes.subarray(-16));
      process.stdout.write(Buffer.concat([c.update(bytes.subarray(12,-16)),c.final()]));
    }' "$@"
}

restoreCheck() {
  mkdir "$DRILL_DIR/archives"
  openssl rand 32 > "$DRILL_DIR/key"
  crypt seal expired </dev/null
  touch -t 200001010000 "$DRILL_DIR/archives/expired.gcm"
  local restored_deleted_accounts
  seed
  sql 'insert into accounts default values'
  dc stop proxy app
  sql "insert into deletion_marker values(gen_random_uuid(), now()-interval '1 day')"
  dc exec -T db pg_dump -U drill -Fc drill | crypt seal snapshot
  sql 'insert into deletion_marker select public_id, now() from accounts join identities on identities.account_id=accounts.id'
  dc exec -T db psql -U drill -Atc 'copy deletion_marker to stdout' | crypt seal journal
  test ! -e "$DRILL_DIR/archives/expired.gcm"
  sql 'create database recovered'
  crypt open snapshot | dc exec -T db pg_restore -U drill -e -d recovered
  sql 'alter database drill rename to original' postgres
  sql 'alter database recovered rename to drill' postgres
  test "$(sql 'select count(*) from accounts')" -eq 2
  test "$(sql 'select count(*) from devices')" -eq 1
  crypt open journal | dc exec -T db psql -U drill -v ON_ERROR_STOP=1 -1 \
    -c 'create temporary table incoming (like deletion_marker including all)' \
    -c 'copy incoming from stdin' \
    -c 'insert into deletion_marker select * from incoming on conflict(account_id) do update
        set deleted_at=least(deletion_marker.deleted_at,excluded.deleted_at)'
  test "$(sql 'select count(*) from deletion_marker join accounts on public_id=account_id')" -eq 1
  dc up --wait --wait-timeout 90 app
  restored_deleted_accounts=$(sql 'select count(*) from accounts join deletion_marker on public_id=account_id')
  test "$restored_deleted_accounts" -eq 0
  test "$(sql 'select count(*) from deletion_marker')" -eq 2
  test "$(sql 'select count(*) from accounts')" -eq 1
  test "$(sql 'select count(*) from identities')" -eq 0
  test "$(sql 'select count(*) from devices')" -eq 0
  echo 'restore OK: deleted=0 survivor=1 identities=0 devices=0'
}

drill restoreCheck
