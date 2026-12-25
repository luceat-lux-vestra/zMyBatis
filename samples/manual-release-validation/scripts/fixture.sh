#!/usr/bin/env bash
# Native disposable manual release fixture. No CI or product runtime changes.
set -euo pipefail
umask 077
fail() { printf 'fixture: %s\n' "$*" >&2; exit 1; }
[[ "$(uname -s)" == Darwin ]] || fail "macOS only"
case "$(uname -m)" in arm64) arch=aarch64 ;; x86_64) arch=x64 ;; *) fail "unsupported architecture" ;; esac
root="$(cd "$(dirname "$0")/.." && pwd -P)"
state="$root/.fixture"
[[ ! -L "$state" ]] || fail "symlinked fixture state"
mkdir -p "$state"
command -v brew >/dev/null || fail "install Homebrew from https://brew.sh first"
fetch() { curl --disable --fail --silent --show-error --location --proto '=https' --proto-redir '=https' --connect-timeout 15 --max-time 300 "$1"; }
read_saved_major() {
  [[ -f "$state/pg-major" ]] || fail "run setup first"
  major="$(cat "$state/pg-major")"
  [[ "$major" =~ ^[1-9][0-9]*$ ]] || fail "invalid saved major"
  data="$state/postgres-$major"
  [[ ! -L "$data" ]] || fail "symlinked data directory"
}
read_major() {
  read_saved_major
  pg="$(brew --prefix "postgresql@$major")/bin"
  [[ -x "$pg/pg_ctl" ]] || fail "selected PostgreSQL binaries missing"
}
read_port() {
  port="$(cat "$state/port")"
  valid_port
}
valid_port() {
  [[ "$port" =~ ^[1-9][0-9]{0,4}$ ]] || fail "invalid port format"
  (( port >= 1024 && port <= 65535 )) || fail "port out of range"
}
pg_running() { [[ -f "$data/PG_VERSION" ]] && "$pg/pg_ctl" -D "$data" status >/dev/null 2>&1; }
pg_client() { local executable="$1"; shift; env -i PATH="$PATH" PGPASSWORD=zmybatis PGCONNECT_TIMEOUT=5 "$pg/$executable" "$@"; }
psql_fixture() { pg_client psql -X -w -h 127.0.0.1 -p "$port" -U zmybatis -d zmybatis -v ON_ERROR_STOP=1 "$@"; }
psql_admin() { pg_client psql -X -w -h 127.0.0.1 -p "$port" -U zmybatis -d postgres -v ON_ERROR_STOP=1 "$@"; }
assert_target() { [[ "$(psql_admin -Atc 'SHOW data_directory')" == "$data" ]] || fail "database identity mismatch; no mutation"; }
stage=""
cleanup() { [[ -z "$stage" ]] || rm -rf -- "$stage"; rmdir "$state/lock"; }
if [[ "${1:-}" != env ]]; then
  mkdir "$state/lock" 2>/dev/null || fail "fixture locked; investigate before removing stale lock"
  trap cleanup EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
fi
setup() {
  if [[ -f "$state/pg-major" ]]; then
    read_saved_major
    [[ ! -f "$data/postmaster.pid" ]] || fail "stop fixture before refreshing tools; investigate any stale PID file"
  fi
  brew update
  unset HOMEBREW_NO_INSTALL_UPGRADE
  brew install jq maven
  local azul_api lts asset checksum url expected jdk version actual formula maven_info maven pg_version
  azul_api='https://api.azul.com/metadata/v1/zulu/packages/'
  lts="$(fetch "${azul_api}?support_term=lts&release_status=ga&availability_types=CA&java_package_type=jdk&os=linux&arch=x86&archive_type=tar.gz&javafx_bundled=false&latest=true&page_size=100" | jq -er 'if type == "array" and length > 0 and length < 100 and all(.[]; type == "object" and (.java_version | type) == "array" and (.java_version | length) > 0 and all(.java_version[]; type == "number" and . >= 0 and floor == . and (tojson | test("^(0|[1-9][0-9]*)$"))) and .java_version[0] >= 1 and .availability_type == "CA" and ((has("release_status") | not) or .release_status == "ga") and ((has("support_term") | not) or .support_term == "lts")) then ([.[].java_version[0]] | max) else error("invalid LTS metadata") end')"
  [[ "$lts" =~ ^[1-9][0-9]*$ ]] || fail "invalid LTS major"
  asset="$(fetch "${azul_api}?java_version=$lts&os=macos&arch=$arch&archive_type=tar.gz&java_package_type=jdk&javafx_bundled=false&crac_supported=false&crs_supported=false&release_status=ga&availability_types=CA&latest=true&include_fields=sha256_hash,openjdk_build_number,release_status,support_term" | jq -ce --arg arch "$arch" --argjson lts "$lts" '[.[] | select(.product == "zulu" and .availability_type == "CA" and .release_status == "ga" and .support_term == "lts" and .latest == true and (.name | endswith("-macosx_" + $arch + ".tar.gz")) and (.java_version | type) == "array" and (.java_version | length) > 0 and .java_version[0] == $lts and all(.java_version[]; type == "number" and . >= 0 and floor == . and (tojson | test("^(0|[1-9][0-9]*)$"))) and (.openjdk_build_number | type == "number" and . > 0 and floor == . and (tojson | test("^[1-9][0-9]*$")))) ] | if length == 1 then .[0] else error("missing or ambiguous macOS JDK archive") end')"
  checksum="$(jq -er '.sha256_hash | select(test("^[a-f0-9]{64}$"))' <<< "$asset")"
  url="$(jq -er '.download_url | select(startswith("https://"))' <<< "$asset")"
  expected="$(jq -er '(.java_version | until(length == 1 or .[-1] != 0; .[:-1]) | map(tostring) | join(".")) + "+" + (.openjdk_build_number | tostring)' <<< "$asset")"
  [[ "$expected" =~ ^[0-9]+([.][0-9]+)*[+][0-9]+$ && "${expected%%[.+]*}" == "$lts" ]] || fail "unexpected JDK metadata"
  jdk="$state/jdk-$checksum"
  if [[ ! -x "$jdk/Contents/Home/bin/java" ]]; then
    [[ ! -e "$jdk" ]] || fail "incomplete JDK cache"
    stage="$(mktemp -d "$state/download.XXXXXXXX")"
    fetch "$url" > "$stage/jdk.tar.gz"
    printf '%s  %s\n' "$checksum" "$stage/jdk.tar.gz" | shasum -a 256 -c - >&2
    mkdir "$stage/unpacked"
    tar -xzf "$stage/jdk.tar.gz" -C "$stage/unpacked"
    local homes=() candidate bundle
    for candidate in "$stage"/unpacked/*/Contents/Home/bin/java "$stage"/unpacked/*/*.jdk/Contents/Home/bin/java; do
      if [[ -x "$candidate" ]]; then
        bundle="$(dirname "$(dirname "$(dirname "$(dirname "$candidate")")")")"
        [[ ! -L "$bundle" && ! -L "$bundle/Contents" ]] && homes+=("$candidate")
      fi
    done
    [[ "${#homes[@]}" == 1 && -x "${homes[0]}" ]] || fail "unexpected JDK archive layout"
    mv "$(dirname "$(dirname "$(dirname "$(dirname "${homes[0]}")")")")" "$jdk"
    rm -rf -- "$stage"; stage=""
  fi
  actual="$("$jdk/Contents/Home/bin/java" -XshowSettings:properties -version 2>&1 | awk '$1 == "java.runtime.version" && $2 == "=" {print $3}')"
  [[ "${actual%-LTS}" == "$expected" ]] || fail "JDK runtime version mismatch"
  version="$(fetch https://www.postgresql.org/versions.json | jq -er '[.[] | select(.current == true and .supported == true)] | if length == 1 and (.[0].major | test("^[1-9][0-9]*$")) and (.[0].latestMinor | test("^[0-9]+$")) then .[0] | .major + "." + .latestMinor else error("invalid current PostgreSQL metadata") end')"
  major="${version%%.*}"; formula="postgresql@$major"
  brew install "$formula"
  pg="$(brew --prefix "$formula")/bin"
  pg_version="$("$pg/postgres" --version)"
  printf 'PostgreSQL expected GA: %s; installed: %s\n' "$version" "$pg_version"
  # Homebrew sets --with-extra-version to append its distributor name.
  case "$pg_version" in
    "postgres (PostgreSQL) $version"|"postgres (PostgreSQL) $version (Homebrew)") ;;
    *) fail "Homebrew has not supplied official GA $version; installed: $pg_version; no fallback" ;;
  esac
  maven="$(brew --prefix maven)/bin/mvn"
  maven_info="$(JAVA_HOME="$jdk/Contents/Home" PATH="$jdk/Contents/Home/bin:$PATH" "$maven" -B -Dstyle.color=never -version)"
  [[ "$maven_info" == *"runtime: $jdk/Contents/Home"* ]] || fail "Maven is not using the selected JDK"
  printf '%s\n' "$maven_info"
  JAVA_HOME="$jdk/Contents/Home" PATH="$jdk/Contents/Home/bin:$PATH" "$maven" -B -ntp -f "$root/pom.xml" compile
  printf '%s\n' "$jdk/Contents/Home" > "$state/java-home.new"; mv "$state/java-home.new" "$state/java-home"
  printf '%s\n' "$major" > "$state/pg-major.new"; mv "$state/pg-major.new" "$state/pg-major"
  printf 'Current Java %s; PostgreSQL %s. JDK: %s\n' "$expected" "$version" "$jdk/Contents/Home"
}
case "${1:-}" in
  setup) setup ;;
  start)
    setup; read_major
    port="${ZMYBATIS_POSTGRES_PORT:-55432}"; valid_port
    [[ ! -f "$data/postmaster.pid" ]] || fail "existing postmaster PID file"
    if [[ ! -f "$data/PG_VERSION" ]]; then
      [[ ! -e "$data" ]] || fail "existing uninitialized data directory"
      stage="$(mktemp -d "$state/init.XXXXXXXX")"
      printf 'zmybatis\n' > "$stage/password"
      "$pg/initdb" -D "$stage/data" --username=zmybatis --pwfile="$stage/password" --auth-local=scram-sha-256 --auth-host=scram-sha-256 --encoding=UTF8 --locale=C
      mv "$stage/data" "$data"; rm -rf -- "$stage"; stage=""
    fi
    [[ "$(cat "$data/PG_VERSION")" == "$major" ]] || fail "data major mismatch"
    printf '%s\n' "$port" > "$state/port"
    "$pg/pg_ctl" -D "$data" -l "$state/postgres-$major.log" -o "-h 127.0.0.1 -p $port -c unix_socket_directories=" -w start
    assert_target
    if [[ ! -f "$data/.fixture-initialized" ]]; then
      exists="$(psql_admin -Atc "SELECT 1 FROM pg_database WHERE datname = 'zmybatis'")"
      if [[ "$exists" != 1 ]]; then pg_client createdb -w -h 127.0.0.1 -p "$port" -U zmybatis zmybatis; fi
      assert_target; psql_fixture --single-transaction -f "$root/db/init.sql"; touch "$data/.fixture-initialized"
    fi
    assert_target; printf 'Fixture: 127.0.0.1:%s/zmybatis (user zmybatis)\n' "$port" ;;
  stop) read_major; if pg_running; then read_port; assert_target; "$pg/pg_ctl" -D "$data" -m fast -w stop; else [[ ! -f "$data/postmaster.pid" ]] || fail "unverified PID file"; printf 'Fixture stopped\n'; fi ;;
  status) read_major; pg_running || fail "fixture not running"; read_port; assert_target; psql_fixture -c 'SELECT version(), current_database()' ;;
  reset) read_major; pg_running || fail "start fixture first"; read_port; assert_target; psql_fixture --single-transaction -f "$root/db/init.sql"; touch "$data/.fixture-initialized" ;;
  env) [[ -f "$state/java-home" ]] || fail "run setup first"; jdk_home="$(cat "$state/java-home")"; [[ "$jdk_home" == "$state"/jdk-*/Contents/Home && -x "$jdk_home/bin/java" ]] || fail "invalid JDK state"; printf "export JAVA_HOME=%q\nexport PATH=%q:\$PATH\n" "$jdk_home" "$jdk_home/bin" ;;
  *) fail "usage: bash scripts/fixture.sh {setup|start|stop|status|reset|env}" ;;
esac
