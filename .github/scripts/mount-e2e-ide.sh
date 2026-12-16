#!/usr/bin/env bash
# Dedicated workflow step owns the EXIT trap. Never source into an unrelated
# lifecycle. Every critical operation explicitly propagates failure.
mount_e2e_distribution() {
  local task="$1" product property
  case "$task" in
    integrationTest) product=IU; property=platformVersion ;;
    dataGripIntegrationTest) product=DB; property=dataGripPlatformVersion ;;
    *) return 1 ;;
  esac
  test "$(uname -m)" = aarch64 || return 1
  test "${BUILD_CANDIDATE:-false}" = true || return 1
  case "$GITHUB_EVENT_NAME" in
    pull_request|workflow_dispatch) ;;
    push) test "$GITHUB_REF" = refs/heads/main || return 1 ;;
    *) return 1 ;;
  esac
  test -z "$(trap -p EXIT)" || { echo "::error::Mount step already owns an EXIT trap"; return 1; }
  local policy_dir prep_start runner_temp
  policy_dir="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../workflow-policy" && pwd -P)" || return 1
  prep_start=$(date +%s%N) || return 1
  runner_temp="$(realpath -e -- "$RUNNER_TEMP")" || return 1
  test "$runner_temp" = "$RUNNER_TEMP" || return 1
  ZMYBATIS_LOCAL_IDE_ROOT=''
  ZMYBATIS_LOCAL_IDE_DEST=''
  ZMYBATIS_LOCAL_IDE_WORK="$(mktemp -d "$runner_temp/zmybatis-local-ide.XXXXXX")" || return 1
  trap 'status=$?; cleanup_e2e_distribution || status=1; exit "$status"' EXIT
  export ZMYBATIS_LOCAL_IDE_TASK="$task"
  export ZMYBATIS_LOCAL_IDE_PROPERTY="$property"
  export ZMYBATIS_LOCAL_IDE_RESOLUTION="$ZMYBATIS_LOCAL_IDE_WORK/resolved.txt"
  cat > "$ZMYBATIS_LOCAL_IDE_WORK/resolve.init.gradle" <<'GROOVY' || return 1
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
    -PpluginVersion="$ZMYBATIS_E2E_CANDIDATE_VERSION" -I "$ZMYBATIS_LOCAL_IDE_WORK/resolve.init.gradle" resolveZmybatisLocalIde || return 1
  local -a resolved
  mapfile -t resolved < "$ZMYBATIS_LOCAL_IDE_RESOLUTION" || return 1
  test "${#resolved[@]}" -eq 2 || return 1
  local source release build root
  source="$(realpath -e -- "${resolved[0]}")" || return 1
  release="${resolved[1]}"
  build="$(python3 "$policy_dir/validate_local_ide.py" "$source" "${GRADLE_USER_HOME:-$HOME/.gradle}" "$product" "$release")" || return 1
  root="$runner_temp/native-ide-distribution"
  mkdir -m 700 -- "$root" || return 1
  ZMYBATIS_LOCAL_IDE_ROOT="$root"
  ZMYBATIS_LOCAL_IDE_DEST="$root/ide"
  mkdir -- "$ZMYBATIS_LOCAL_IDE_DEST" || return 1
  # util-linux may implement bind,ro as bind then remount. No Starter consumer
  # runs before the kernel flags and EROFS control are verified. The backing
  # cache remains writable by this same disposable runner; this is not a sandbox.
  sudo -n mount -o bind,ro "$source" "$ZMYBATIS_LOCAL_IDE_DEST" || return 1
  findmnt -n -o OPTIONS --mountpoint "$ZMYBATIS_LOCAL_IDE_DEST" | tr ',' '\n' | grep -qx ro || return 1
  SOURCE="$source" DEST="$ZMYBATIS_LOCAL_IDE_DEST" python3 - <<'PY' || return 1
import errno
import os
from pathlib import Path
source = Path(os.environ["SOURCE"])
dest = Path(os.environ["DEST"])
if not os.path.samestat(source.stat(), dest.stat()):
    raise SystemExit("Mount does not identify the resolved distribution")
name = ".zmybatis-readonly-mount-negative-control"
if (source / name).exists() or (source / name).is_symlink():
    raise SystemExit("Unexpected negative control file")
try:
    fd = os.open(dest / name, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600)
except OSError as exc:
    if exc.errno != errno.EROFS:
        raise SystemExit("Mount did not reject writes with EROFS") from None
else:
    os.close(fd)
    (dest / name).unlink()
    raise SystemExit("Distribution mount is writable")
if (source / name).exists() or (dest / name).exists():
    raise SystemExit("Negative control left a file")
PY
  cmp "$source/product-info.json" "$ZMYBATIS_LOCAL_IDE_DEST/product-info.json" || return 1
  cmp "$source/build.txt" "$ZMYBATIS_LOCAL_IDE_DEST/build.txt" || return 1
  python3 "$policy_dir/validate_local_ide.py" mounted "$ZMYBATIS_LOCAL_IDE_DEST" "$product" "$release" "$build" || return 1
  export ZMYBATIS_E2E_LOCAL_IDE="$ZMYBATIS_LOCAL_IDE_DEST"
  export ZMYBATIS_E2E_LOCAL_IDE_BUILD="$build"
  export ZMYBATIS_E2E_LOCAL_IDE_RELEASE="$release"
  export ZMYBATIS_E2E_LOCAL_IDE_PRODUCT="$product"
  echo "E2E_LOCAL_DISTRIBUTION_MOUNT_PASS product=$product build=$build prep_ms=$(( ($(date +%s%N) - prep_start) / 1000000 ))"
}

cleanup_e2e_distribution() {
  local start status=0
  start=$(date +%s%N)
  if [ -n "${ZMYBATIS_LOCAL_IDE_DEST:-}" ]; then
    if mountpoint -q "$ZMYBATIS_LOCAL_IDE_DEST"; then
      findmnt -n -o OPTIONS --mountpoint "$ZMYBATIS_LOCAL_IDE_DEST" | tr ',' '\n' | grep -qx ro || status=1
      sudo -n umount "$ZMYBATIS_LOCAL_IDE_DEST" || status=1
    fi
    if mountpoint -q "$ZMYBATIS_LOCAL_IDE_DEST"; then
      status=1
    elif [ -d "$ZMYBATIS_LOCAL_IDE_DEST" ]; then
      rmdir -- "$ZMYBATIS_LOCAL_IDE_DEST" || status=1
    fi
  fi
  if [ -n "${ZMYBATIS_LOCAL_IDE_ROOT:-}" ] && [ -d "$ZMYBATIS_LOCAL_IDE_ROOT" ]; then
    rm -f -- "$ZMYBATIS_LOCAL_IDE_ROOT/ide.vmoptions" || status=1
    rmdir -- "$ZMYBATIS_LOCAL_IDE_ROOT" || status=1
  fi
  if [ -n "${ZMYBATIS_LOCAL_IDE_WORK:-}" ] && [ -d "$ZMYBATIS_LOCAL_IDE_WORK" ]; then
    rm -f -- "$ZMYBATIS_LOCAL_IDE_WORK/resolve.init.gradle" "$ZMYBATIS_LOCAL_IDE_WORK/resolved.txt" || status=1
    rmdir -- "$ZMYBATIS_LOCAL_IDE_WORK" || status=1
  fi
  if [ "$status" -ne 0 ]; then
    echo "::error::Local IDE distribution cleanup or read-only verification failed"
    return 1
  fi
  echo "E2E_LOCAL_DISTRIBUTION_CLEANUP_PASS cleanup_ms=$(( ($(date +%s%N) - start) / 1000000 ))"
}
