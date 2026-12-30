#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "${BASH_SOURCE[0]}")/.."
[[ ! -L build && -x chrome-plugin/node_modules/.bin/vite ]] || exit 2
[[ $# == 0 || ( $# == 1 && ( $1 == --m0 || $1 == --chrome-only ) ) ]] || exit 2
isolated=(env -i PATH="$PATH" HOME="$HOME" JAVA_HOME="${JAVA_HOME:-}")
mkdir -p build
work=$(mktemp -d "$PWD/build/local-clients.XXXXXXXX")
trap 'rm -rf "$work"' EXIT
# Only tracked client inputs from one revision; never copy .env, dist, syntax-api or IDE state.
inputs=(chrome-plugin shared-fixtures)
if [[ $# == 0 ]]; then
  inputs+=(build.gradle.kts settings.gradle.kts gradle.properties gradle gradlew intellij-plugin)
fi
git archive HEAD "${inputs[@]}" | tar -x -C "$work"
ln -s "$PWD/chrome-plugin/node_modules" "$work/chrome-plugin/node_modules"
export SYNTAX_OFFLINE_E2E=1 npm_config_offline=true
export VITE_OFFICIAL_ORIGIN=http://127.0.0.1:18765 VITE_OFFICIAL_ID=gncenmibgbfjkolajppdkpehhomdlcna
if [[ ${1:-} == --m0 ]]; then export VITE_OFFICIAL_ORIGIN=http://127.0.0.1:28765; fi
unset VITE_DEV_OFFICIAL_ID VITE_DEV_OFFICIAL_ORIGIN NODE_ENV
(
  cd "$work"
  node --input-type=module "-" "${1:-}" <<'JS'
import { readFileSync, writeFileSync } from 'node:fs';
const origin = process.env.VITE_OFFICIAL_ORIGIN;
function patch(path, before, after) {
  const source = readFileSync(path, 'utf8');
  if (source.split(before).length !== 2) throw Error(`Unexpected source: ${path}`);
  writeFileSync(path, source.replace(before, () => after));
}
const file = 'chrome-plugin/manifest.json';
const manifest = JSON.parse(readFileSync(file));
if (manifest.key || manifest.host_permissions) throw Error('Review manifest identity and permissions');
manifest.name += '（本机联调）';
manifest.key = 'MIIBIjANBgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAl4afrZg5oxTjIIOTary65764BcEAQcBxWLfDjCmYHY8zR/nDPJkfCQn6v+VagbQQqQDt8kwDIu/5rTF/1JYqfam3dUK++Uqikh2HC/wOFbgI+WOQFexMI9t9X44Ywb8efv/QMtsCcPfiEF3kpL+R51D4HcMODxv/Okk3ngKTUb4PPwMe+7GUXItVk0tFS/R5GQqY553yFz5Rp2e7WytKwT8dEUqaolpGIfCGOpm+PymmP/cuUgTwNk2RmSPBTHwDCCxDbkzH6Ubi1sQwiA3nas4pXe68N6emigsjyfHh6imrtrPVe4F/tqC5+c8XfiH4SFLO8BxCYfOlJTdVdTsoBwIDAQAB';
// Chrome match patterns grant the host, not a port. Pin the port in the shared build guard used by popup, options and SW.
manifest.host_permissions = ['http://127.0.0.1/*'];
manifest.optional_host_permissions = manifest.optional_host_permissions.filter(x => !manifest.host_permissions.includes(x));
writeFileSync(file, JSON.stringify(manifest));
patch('chrome-plugin/src/background/config-repository.ts', String.raw`!/^https:\/\/[a-z0-9.-]+$/.test(origin)`, `origin !== "${origin}"`);
if (process.argv[2]) process.exit(0);
const base = 'intellij-plugin/src/main/kotlin/dev/codetui/englishsyntax/';
const auth = base + 'settings/OfficialAuth.kt';
patch(auth, 'OFFICIAL_ORIGIN: String? = null', `OFFICIAL_ORIGIN: String? = "${origin}"`);
patch(auth, 'origin == "https://${uri.rawAuthority}"', 'origin == OFFICIAL_ORIGIN');
patch(base + 'model/OfficialClient.kt', '(origin == "https://${uri.rawAuthority}" ||\n      origin == "http://127.0.0.1:${uri.port}")', `origin == "${origin}"`);
// Do not route authorization or model traffic through the IDE's proxy selector.
for (const path of [auth, base + 'model/OfficialClient.kt']) {
  patch(path, 'HttpClient.newBuilder()', 'HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)');
}
const test = auth.replace('/main/', '/test/').replace('.kt', 'Test.kt');
writeFileSync(test, readFileSync(test, 'utf8').replaceAll('https://test.invalid', origin));
patch(test, 'assertNull(repo.officialAuth)\n    repo.save', `assertEquals("${origin}", repo.officialAuth?.origin)
    assertFailsWith<IllegalArgumentException> { OfficialAuth(store, "http://127.0.0.1:18766") }
    repo.save`);
JS
  (cd chrome-plugin && npm run build)
  if [[ $# != 0 ]]; then exit 0; fi
  ./gradlew --offline --no-configuration-cache -x buildSearchableOptions :intellij-plugin:buildPlugin :intellij-plugin:test --tests '*OfficialAuthTest.oneCallbackPerGrant'
)
if [[ ${1:-} == --m0 ]]; then
  # Never package the working tree's private local settings in the fixture.
  init=${M0_INIT:-$work/m0.gradle}
  if [[ -z ${M0_INIT:-} ]]; then
    git archive HEAD syntax-api/src/main/resources/application-local.properties | tar -x -C "$work"
    printf '%s\n' "allprojects { afterEvaluate { p -> p.sourceSets.main.resources.exclude 'application-local.properties'; p.processResources.from(new File(p.file(p.property('extension')).parentFile.parentFile,'syntax-api/src/main/resources')) } }" > "$init"
  fi
  "${isolated[@]}" ./gradlew --offline -p syntax-api -I "$init" -PisolatedTests m0 -Pextension="$work/chrome-plugin/dist"
  exit 0
fi
node deploy/local-clients-test.mjs "$work/chrome-plugin/dist"
if [[ ${1:-} == --chrome-only ]]; then
  [[ ! -L build/local-clients ]] || exit 2
  mkdir -p build/local-clients
  rm -rf build/local-clients/chrome
  mv "$work/chrome-plugin/dist" build/local-clients/chrome
  printf 'build/local-clients/chrome/ %s\n' "$VITE_OFFICIAL_ID"
  exit 0
fi
mkdir "$work/out"
mv "$work/chrome-plugin/dist" "$work/out/chrome"
zips=("$work"/intellij-plugin/build/distributions/*.zip)
[[ ${#zips[@]} == 1 ]]
python3 - "${zips[0]}" <<'PY'
from io import BytesIO
from zipfile import ZipFile
import sys
with ZipFile(sys.argv[1]) as bundle:
    plugin, = [name for name in bundle.namelist() if name.startswith('intellij-plugin/lib/intellij-plugin-')
               and name.endswith('.jar') and not name.endswith('-searchableOptions.jar')]
    with ZipFile(BytesIO(bundle.read(plugin))) as jar:
        if b'<id>dev.codetui.english-syntax-idea</id>' not in jar.read('META-INF/plugin.xml'):
            sys.exit('Unexpected plugin identity')
        for cls in ['settings/OfficialAuthKt', 'model/OfficialClient']:
            if b'http://127.0.0.1:18765' not in jar.read('dev/codetui/englishsyntax/' + cls + '.class'):
                sys.exit('Missing local origin: ' + cls)
PY
mv "${zips[0]}" "$work/out/idea-local.zip"
rm -rf build/local-clients
mv "$work/out" build/local-clients
printf 'build/local-clients/{chrome/,idea-local.zip}\ndeploy/local.sh up %s\n' "$VITE_OFFICIAL_ID"
