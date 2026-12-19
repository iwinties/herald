#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "${SCRIPT_DIR}/../.." && pwd)"

die() { echo "ERROR: $*" >&2; exit 1; }

echo "==> Checking zero third-party npm dependencies under webos/installer"
if [ -d "${SCRIPT_DIR}/node_modules" ]; then
  echo "ERROR: Forbidden node_modules directory found in webos/installer!" >&2
  exit 1
fi

node -e '
const fs = require("node:fs");
const pkg = JSON.parse(fs.readFileSync(process.argv[1], "utf8"));
const deps = Object.keys(pkg.dependencies || {});
const devDeps = Object.keys(pkg.devDependencies || {});
if (deps.length > 0 || devDeps.length > 0) {
  console.error("ERROR: package.json must declare zero dependencies/devDependencies");
  process.exit(1);
}
if (pkg.type !== "module") {
  console.error("ERROR: package.json must set type: module");
  process.exit(1);
}
' "${SCRIPT_DIR}/package.json"

echo "==> Running node --check on all .mjs modules and app/wwwroot/app.js"
while IFS= read -r -d '' jsfile; do
  node --check "${jsfile}"
done < <(find "${SCRIPT_DIR}" -type f -name '*.mjs' -print0)
node --check "${SCRIPT_DIR}/app/wwwroot/app.js"

echo "==> Running Node test suites (discovery/devmode, transport, app/wizard)"
node --test \
  "${SCRIPT_DIR}/tests/discovery_devmode.test.mjs" \
  "${SCRIPT_DIR}/tests/transport.test.mjs" \
  "${SCRIPT_DIR}/tests/app_wizard.test.mjs"

echo "==> Verifying Home Assistant Add-on icon byte-identity, YAML files, and Dockerfile COPY contexts"
cmp "${REPO_ROOT}/custom_components/herald/brand/icon.png" \
    "${SCRIPT_DIR}/ha-addon/herald_webos_installer/icon.png"

# Home Assistant Supervisor discovers add-ons from the repository root (repository.yaml plus
# herald_webos_installer/). That copy must stay byte-identical to the add-on built and tested here.
echo "==> Verifying the public add-on repository copy (repository.yaml, herald_webos_installer/)"
diff -r "${REPO_ROOT}/herald_webos_installer" "${SCRIPT_DIR}/ha-addon/herald_webos_installer" \
  || die "herald_webos_installer/ differs from webos/installer/ha-addon/herald_webos_installer/"
[ -x "${REPO_ROOT}/herald_webos_installer/run.sh" ] || die "herald_webos_installer/run.sh must be executable"
cmp "${REPO_ROOT}/repository.yaml" "${SCRIPT_DIR}/ha-addon/repository.yaml" \
  || die "repository.yaml differs from webos/installer/ha-addon/repository.yaml"

python3 - "${SCRIPT_DIR}" <<'PY'
from pathlib import Path
import json
import re
import shlex
import sys

installer_root = Path(sys.argv[1])
root = installer_root / "ha-addon"
addon_dir = root / "herald_webos_installer"
version = json.loads((installer_root / "package.json").read_text())["version"]
if not re.fullmatch(r"[0-9]+[.][0-9]+[.][0-9]+", version):
    sys.exit("Invalid webOS installer version")
for file, expected in (
    (addon_dir / "config.yaml", f'version: "{version}"'),
    (addon_dir / "Dockerfile", f"ARG APP_IMAGE=ghcr.io/iwinties/herald-webos-installer:{version}"),
    (installer_root / "app/wizard_server.mjs", f'version: "{version}",'),
):
    if expected not in {line.strip() for line in file.read_text().splitlines()}:
        sys.exit(f"{file.name} does not match installer {version}")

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
    installer_root / "Dockerfile",
    installer_root / "docker-compose.yml",
]
for f in required_files:
    if not f.is_file() or f.stat().st_size == 0:
        raise SystemExit(f"Missing or empty HA add-on/container file: {f}")

cfg_text = (addon_dir / "config.yaml").read_text(encoding="utf-8")
for needle in (
    'slug: "herald_webos_installer"',
    'image: "ghcr.io/iwinties/herald-webos-installer-{arch}"',
    "ingress: true",
    "ingress_port: 8098",
    "host_network: true",
    "boot: auto",
    "amd64",
    "aarch64",
    "devmode_renew_interval_hours: 24",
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
        installer_root / "docker-compose.yml",
    ):
        parsed = yaml.safe_load(ypath.read_text(encoding="utf-8"))
        if not isinstance(parsed, dict) or not parsed:
            raise SystemExit(f"Invalid YAML object in {ypath}")

print("HA add-on structure, Dockerfile COPY context audits, and YAML validation PASSED.")
PY

if command -v shellcheck >/dev/null 2>&1; then
  echo "==> Running shellcheck on webos/installer shell scripts"
  shellcheck "${SCRIPT_DIR}/build.sh" "${SCRIPT_DIR}/ha-addon/herald_webos_installer/run.sh"
fi

if [ -f "${SCRIPT_DIR}/homebrew-repo/validate_homebrew_repo.mjs" ]; then
  echo "==> Running webosbrew Homebrew Channel repository validator"
  node "${SCRIPT_DIR}/homebrew-repo/validate_homebrew_repo.mjs"
fi

echo "==> ALL HERALD WEBOS INSTALLER CHECKS PASSED"
