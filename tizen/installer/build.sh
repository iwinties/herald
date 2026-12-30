#!/usr/bin/env bash
# Offline build and tests for the Samsung Tizen installer.
# usage: bash tizen/installer/build.sh [--release-binaries]
# --release-binaries also publishes self-contained single-file desktop installers to
# out/tizen-installer/ (herald-tizen-installer-<version>-{linux-x64,osx-arm64,win-x64.exe}
# with .sha256 sidecars) after every check passes. tools/release.sh build uses this mode.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

die() { echo "ERROR: $*" >&2; exit 1; }
release_binaries=false
if [ "$#" -gt 1 ]; then
  echo "usage: bash tizen/installer/build.sh [--release-binaries]" >&2
  exit 2
fi
case "${1:-}" in
  '') ;;
  --release-binaries) release_binaries=true ;;
  *)
    echo "usage: bash tizen/installer/build.sh [--release-binaries]" >&2
    exit 2
    ;;
esac

echo "==> Checking zero NuGet <PackageReference> entries under tizen/installer"
if grep -rn --exclude-dir=bin --exclude-dir=obj --include='*.csproj' --include='*.props' --include='*.targets' 'PackageReference' "${SCRIPT_DIR}"; then
  echo "ERROR: Found forbidden PackageReference in tizen/installer!" >&2
  exit 1
fi

echo "==> Building Herald.TizenInstaller.sln (Release, warnings as errors)"
dotnet build "${SCRIPT_DIR}/Herald.TizenInstaller.sln" -c Release --nologo

echo "==> Running SDB & TV discovery tests (T01)"
dotnet run -c Release --no-build --project "${SCRIPT_DIR}/sdb.tests/Herald.TizenInstaller.Sdb.Tests.csproj"

echo "==> Running Samsung OAuth, CA & Cert Profile tests (T02)"
dotnet run -c Release --no-build --project "${SCRIPT_DIR}/cert.tests/Herald.TizenInstaller.Cert.Tests.csproj"

echo "==> Running XMLDSIG Signer, Verifier & Release Client tests (T03)"
dotnet run -c Release --no-build --project "${SCRIPT_DIR}/signing.tests/Herald.TizenInstaller.Signing.Tests.csproj"

echo "==> Running CLI, Web Wizard & HA Add-on tests (T04)"
dotnet run -c Release --no-build --project "${SCRIPT_DIR}/app.tests/Herald.TizenInstaller.App.Tests.csproj"

echo "==> Running Web Wizard OAuth JS behavioral tests (T04)"
node --test "${SCRIPT_DIR}/app.tests/wizard-oauth.test.mjs"

echo "==> Verifying Home Assistant Add-on icon byte-identity and YAML files"
cmp "${REPO_ROOT}/custom_components/herald/brand/icon.png" \
    "${SCRIPT_DIR}/ha-addon/herald_tizen_installer/icon.png"

# Home Assistant Supervisor discovers add-ons from the repository root (repository.yaml plus
# herald_tizen_installer/). That copy must stay byte-identical to the add-on built and tested here.
echo "==> Verifying the public add-on repository copy (repository.yaml, herald_tizen_installer/)"
diff -r "${REPO_ROOT}/herald_tizen_installer" "${SCRIPT_DIR}/ha-addon/herald_tizen_installer" \
  || die "herald_tizen_installer/ differs from tizen/installer/ha-addon/herald_tizen_installer/"
[ -x "${REPO_ROOT}/herald_tizen_installer/run.sh" ] || die "herald_tizen_installer/run.sh must be executable"
version="$(sed -n 's:.*<Version>\([^<]*\)</Version>.*:\1:p' "${SCRIPT_DIR}/app/Herald.TizenInstaller.csproj" | head -n 1)"
grep -Fxq "version: \"${version}\"" "${REPO_ROOT}/herald_tizen_installer/config.yaml" \
  || die "herald_tizen_installer/config.yaml does not match installer ${version}"
grep -Fxq "ARG APP_IMAGE=ghcr.io/iwinties/herald-tizen-installer:${version}" "${REPO_ROOT}/herald_tizen_installer/Dockerfile" \
  || die "herald_tizen_installer/Dockerfile does not match installer ${version}"
cmp "${REPO_ROOT}/repository.yaml" "${SCRIPT_DIR}/ha-addon/repository.yaml" \
  || die "repository.yaml differs from tizen/installer/ha-addon/repository.yaml"

python3 - "${SCRIPT_DIR}" <<'PY'
from pathlib import Path
import re
import shlex
import sys

installer_root = Path(sys.argv[1])
root = installer_root / "ha-addon"
addon_dir = root / "herald_tizen_installer"
required_files = [
    root / "repository.yaml",
    addon_dir / "config.yaml",
    addon_dir / "build.yaml",
    addon_dir / "Dockerfile",
    addon_dir / "run.sh",
    addon_dir / "DOCS.md",
    addon_dir / "README.md",
    addon_dir / "translations" / "en.yaml",
    addon_dir / "icon.png",
]
for f in required_files:
    if not f.is_file() or f.stat().st_size == 0:
        raise SystemExit(f"Missing or empty HA add-on file: {f}")

cfg_text = (addon_dir / "config.yaml").read_text(encoding="utf-8")
for needle in (
    'slug: "herald_tizen_installer"',
    'image: "ghcr.io/iwinties/herald-tizen-installer-{arch}"',
    "ingress: true",
    "ingress_port: 8099",
    "host_network: true",
    "boot: auto",
    "amd64",
    "aarch64",
):
    if needle not in cfg_text:
        raise SystemExit(f"config.yaml missing required entry: {needle}")

def audit_dockerfile_copy_context(dockerfile: Path, context_dir: Path) -> None:
    resolved_ctx = context_dir.resolve()
    for lineno, raw in enumerate(dockerfile.read_text(encoding="utf-8").splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        if not re.match(r"^COPY\s+", line, re.IGNORECASE):
            continue
        tokens = shlex.split(line)[1:]
        has_from = False
        args = []
        for tok in tokens:
            if tok.startswith("--from="):
                has_from = True
            elif tok.startswith("--"):
                continue
            else:
                args.append(tok)
        if has_from:
            continue
        if len(args) < 2:
            raise SystemExit(f"{dockerfile}:{lineno}: malformed COPY instruction: {line}")
        for src in args[:-1]:
            candidate = (resolved_ctx / src.rstrip("/")).resolve()
            try:
                candidate.relative_to(resolved_ctx)
            except ValueError:
                raise SystemExit(f"{dockerfile}:{lineno}: COPY source escapes context {context_dir}: {src}")
            if not candidate.exists():
                raise SystemExit(f"{dockerfile}:{lineno}: COPY source '{src}' missing in context {context_dir}")

audit_dockerfile_copy_context(addon_dir / "Dockerfile", addon_dir)
audit_dockerfile_copy_context(installer_root / "Dockerfile", installer_root)

try:
    import yaml  # type: ignore
except ImportError:
    yaml = None

if yaml is not None:
    for ypath in (
        root / "repository.yaml",
        addon_dir / "config.yaml",
        addon_dir / "build.yaml",
        addon_dir / "translations" / "en.yaml",
    ):
        parsed = yaml.safe_load(ypath.read_text(encoding="utf-8"))
        if not isinstance(parsed, dict) or not parsed:
            raise SystemExit(f"Invalid YAML object in {ypath}")

print("HA add-on structure, Dockerfile COPY context audits, and YAML validation PASSED.")
PY

if command -v shellcheck >/dev/null 2>&1; then
  echo "==> Running shellcheck on installer shell scripts"
  shellcheck "${SCRIPT_DIR}/build.sh" "${SCRIPT_DIR}/ha-addon/herald_tizen_installer/run.sh"
fi

if [ -f "${SCRIPT_DIR}/apps2samsung/validate_apps2samsung.py" ]; then
  echo "==> Running Apps2Samsung catalog & Format v1 signed repo validator (T05)"
  python3 "${SCRIPT_DIR}/apps2samsung/validate_apps2samsung.py"
fi

if [ "${release_binaries}" = true ]; then
  csproj="${SCRIPT_DIR}/app/Herald.TizenInstaller.csproj"
  inst_ver="$(sed -n 's:.*<Version>\([^<]*\)</Version>.*:\1:p' "${csproj}" | head -n 1)"
  [[ ${inst_ver} =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || die "invalid <Version> in ${csproj}"
  grep -q "AppVersion = \"${inst_ver}\";" "${SCRIPT_DIR}/app/CliCommandRouter.cs" \
    || die "CliCommandRouter.AppVersion differs from the project <Version> ${inst_ver}"

  out_dir="${REPO_ROOT}/out/tizen-installer"
  mkdir -p "${out_dir}"
  publish_root="$(mktemp -d "${TMPDIR:-/tmp}/herald-tizen-installer.XXXXXX")"
  trap 'rm -rf -- "${publish_root}"' EXIT
  for rid in linux-x64 osx-arm64 win-x64; do
    suffix=""
    if [ "${rid}" = win-x64 ]; then suffix=".exe"; fi
    name="herald-tizen-installer-${inst_ver}-${rid}${suffix}"
    rm -f -- "${out_dir:?}/${name}" "${out_dir:?}/${name}.sha256"
    echo "==> Publishing self-contained single-file ${name}"
    dotnet publish "${csproj}" -c Release -r "${rid}" --self-contained true --nologo \
      -p:PublishSingleFile=true -p:DebugType=None -p:DebugSymbols=false \
      -o "${publish_root}/${rid}"
    built="${publish_root}/${rid}/herald-tizen-installer${suffix}"
    [ -f "${built}" ] || die "dotnet publish did not produce ${built}"
    extra="$(find "${publish_root}/${rid}" -type f ! -path "${built}" -print)"
    [ -z "${extra}" ] || die "single-file publish for ${rid} left extra files: ${extra}"
    cp "${built}" "${out_dir}/${name}"
    chmod 0755 "${out_dir}/${name}"
    (cd "${out_dir}" && sha256sum "${name}" > "${name}.sha256")
  done

  host_binary="${out_dir}/herald-tizen-installer-${inst_ver}-linux-x64"
  if [ "$(uname -s)-$(uname -m)" = Linux-x86_64 ]; then
    echo "==> Smoke-testing ${host_binary##*/} --version"
    version_line="$("${host_binary}" --version)"
    [ "${version_line}" = "herald-tizen-installer ${inst_ver}" ] \
      || die "unexpected --version output from ${host_binary##*/}: ${version_line}"
  fi
  echo "==> Desktop installer binaries in out/tizen-installer/:"
  (cd "${out_dir}" && ls -l "herald-tizen-installer-${inst_ver}-"*)
fi

echo "==> ALL HERALD TIZEN INSTALLER CHECKS PASSED"
