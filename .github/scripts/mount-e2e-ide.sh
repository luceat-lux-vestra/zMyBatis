#!/usr/bin/env bash
# Source from the isolated workflow policy directory, on disposable hosted ARM64
# runners only. Caller owns set -euo pipefail. No cache mutation or writable fallback.
mount_e2e_distribution() {
  local task="$1" product property
  case "$task" in
    integrationTest) product=IU; property=platformVersion ;;
    dataGripIntegrationTest) product=DB; property=dataGripPlatformVersion ;;
    *) return 1 ;;
  esac
  test "$(uname -m)" = aarch64
  test "$GITHUB_EVENT_NAME" = pull_request
  local policy_dir
  policy_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../workflow-policy" && pwd -P)"
  local prep_start
  prep_start=$(date +%s%N)
  local work
  work="$(mktemp -d "$RUNNER_TEMP/zmybatis-local-ide.XXXXXX")"
  export ZMYBATIS_LOCAL_IDE_TASK="$task"
  export ZMYBATIS_LOCAL_IDE_PROPERTY="$property"
  export ZMYBATIS_LOCAL_IDE_RESOLUTION="$work/resolved.txt"
  cat > "$work/resolve.init.gradle" <<'GROOVY'
gradle.projectsEvaluated {
    def root = gradle.rootProject
    root.tasks.register('resolveZmybatisLocalIde') {
        doLast {
            def task = root.tasks.named(System.getenv('ZMYBATIS_LOCAL_IDE_TASK')).get()
            def path = task.platformPath.toRealPath()
            def release = root.providers.gradleProperty(System.getenv('ZMYBATIS_LOCAL_IDE_PROPERTY')).get()
            new File(System.getenv('ZMYBATIS_LOCAL_IDE_RESOLUTION')).text = path.toString() + '\n' + release + '\n'
        }
    }
}
GROOVY
  ./gradlew --no-configuration-cache --console=plain -Dorg.gradle.java.installations.fromEnv=JAVA_HOME \
    -PpluginVersion="$ZMYBATIS_E2E_CANDIDATE_VERSION" -I "$work/resolve.init.gradle" resolveZmybatisLocalIde
  local -a resolved
  mapfile -t resolved < "$ZMYBATIS_LOCAL_IDE_RESOLUTION"
  test "${#resolved[@]}" -eq 2
  local source release build
  source="$(realpath -e -- "${resolved[0]}")"
  release="${resolved[1]}"
  build="$(python3 "$policy_dir/validate_local_ide.py" "$source" "${GRADLE_USER_HOME:-$HOME/.gradle}" "$product" "$release")"
  local runner_temp
  runner_temp="$(realpath -e -- "$RUNNER_TEMP")"
  test "$runner_temp" = "$RUNNER_TEMP"
  ZMYBATIS_LOCAL_IDE_ROOT="$runner_temp/native-ide-distribution"
  ZMYBATIS_LOCAL_IDE_DEST="$ZMYBATIS_LOCAL_IDE_ROOT/ide"
  mkdir -- "$ZMYBATIS_LOCAL_IDE_ROOT"
  trap 'status=$?; cleanup_e2e_distribution || status=1; exit "$status"' EXIT
  mkdir -- "$ZMYBATIS_LOCAL_IDE_DEST"
  sudo -n mount --bind "$source" "$ZMYBATIS_LOCAL_IDE_DEST"
  sudo -n mount -o remount,bind,ro "$ZMYBATIS_LOCAL_IDE_DEST"
  findmnt -n -o OPTIONS --mountpoint "$ZMYBATIS_LOCAL_IDE_DEST" | tr ',' '\n' | grep -qx ro
  SOURCE="$source" DEST="$ZMYBATIS_LOCAL_IDE_DEST" python3 - <<'PY'
import errno
import os
from pathlib import Path
source = Path(os.environ["SOURCE"])
dest = Path(os.environ["DEST"])
assert os.path.samestat(source.stat(), dest.stat())
name = ".zmybatis-readonly-mount-negative-control"
assert not (source / name).exists() and not (source / name).is_symlink()
try:
    fd = os.open(dest / name, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
except OSError as exc:
    assert exc.errno == errno.EROFS, exc
else:
    os.close(fd)
    (dest / name).unlink()
    raise AssertionError("distribution mount is writable")
assert not (source / name).exists() and not (dest / name).exists()
PY
  cmp "$source/product-info.json" "$ZMYBATIS_LOCAL_IDE_DEST/product-info.json"
  cmp "$source/build.txt" "$ZMYBATIS_LOCAL_IDE_DEST/build.txt"
  export ZMYBATIS_E2E_LOCAL_IDE="$ZMYBATIS_LOCAL_IDE_DEST"
  export ZMYBATIS_E2E_LOCAL_IDE_BUILD="$build"
  export ZMYBATIS_E2E_LOCAL_IDE_RELEASE="$release"
  export ZMYBATIS_E2E_LOCAL_IDE_PRODUCT="$product"
  echo "E2E_LOCAL_DISTRIBUTION_MOUNT_PASS product=$product build=$build prep_ms=$(( ($(date +%s%N) - prep_start) / 1000000 ))"
}

cleanup_e2e_distribution() {
  local start status=0
  start=$(date +%s%N)
  if mountpoint -q "$ZMYBATIS_LOCAL_IDE_DEST"; then
    findmnt -n -o OPTIONS --mountpoint "$ZMYBATIS_LOCAL_IDE_DEST" | tr ',' '\n' | grep -qx ro || status=1
    sudo -n umount "$ZMYBATIS_LOCAL_IDE_DEST" || return 1
  fi
  if mountpoint -q "$ZMYBATIS_LOCAL_IDE_DEST"; then return 1; fi
  if [ -d "$ZMYBATIS_LOCAL_IDE_DEST" ]; then rmdir -- "$ZMYBATIS_LOCAL_IDE_DEST" || return 1; fi
  # Starter writes its patched VM options beside the mounted distribution.
  # Remove only that known disposable file, never recurse into the mount/cache.
  rm -f -- "$ZMYBATIS_LOCAL_IDE_ROOT/ide.vmoptions" || return 1
  rmdir -- "$ZMYBATIS_LOCAL_IDE_ROOT" || return 1
  echo "E2E_LOCAL_DISTRIBUTION_CLEANUP_PASS cleanup_ms=$(( ($(date +%s%N) - start) / 1000000 ))"
  return "$status"
}
