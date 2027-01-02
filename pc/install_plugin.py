#!/usr/bin/env python3
"""Install or uninstall the antigravity-remote-bridge plugin (stdlib only)."""

from __future__ import annotations

import argparse
import json
import os
import shutil
import subprocess
import sys
from pathlib import Path

PLUGIN_NAME = "antigravity-remote-bridge"
REPO_ROOT = Path(__file__).resolve().parent.parent
DEFAULT_SOURCE = REPO_ROOT / "plugin" / PLUGIN_NAME
DEFAULT_TARGET = Path.home() / ".gemini" / "config" / "plugins" / PLUGIN_NAME
KNOWN_NEIGHBORS = (
    "agy-fast",
    "agy-powertools",
    "antigravity-subagent-hub",
    "gdrive",
    "gemini-advisor",
)


def is_junction(path: Path) -> bool:
    try:
        attrs = os.lstat(path).st_file_attributes
    except (OSError, AttributeError):
        return False
    return bool(attrs & 0x400)


def absolute_no_follow(p: Path) -> Path:
    """Absolute path WITHOUT resolving symlinks/junctions (critical for uninstall)."""
    return Path(os.path.abspath(os.path.expanduser(str(p))))


def is_link(path: Path) -> bool:
    try:
        if is_junction(path) or path.is_symlink():
            return True
    except (OSError, AttributeError):
        pass
    try:
        return os.path.normcase(os.path.realpath(path)) != os.path.normcase(os.path.abspath(path))
    except OSError:
        return False


def read_plugin_name(directory: Path) -> str | None:
    manifest = directory / "plugin.json"
    try:
        data = json.loads(manifest.read_text(encoding="utf-8"))
    except (OSError, ValueError):
        return None
    return data.get("name") if isinstance(data, dict) else None


def whitelist_files(source: Path) -> list[Path]:
    files = [source / name for name in ("plugin.json", "mcp_config.json")]
    for folder, suffix in (("skills", ".md"), ("mcp", ".py")):
        base = source / folder
        if not base.is_dir():
            continue
        for path in sorted(base.rglob("*")):
            if not path.is_file():
                continue
            rel_parts = path.relative_to(base).parts
            if any(part == "__pycache__" or part.startswith(".") for part in rel_parts):
                continue
            if path.suffix.lower() != suffix:
                continue
            if path.name.startswith("~") or path.name.endswith((".pyc", ".pyo")):
                continue
            files.append(path)
    unique = sorted(set(files), key=lambda p: p.relative_to(source).as_posix())
    return [p for p in unique if p.is_file()]


BUNDLE_PC_SUFFIXES = (".py", ".sh", ".cmd", ".ps1", ".html", ".mjs")
BUNDLE_RELAY_FILES = ("Dockerfile", "package.json", "server.mjs", "README.md")
# Runtime state that must survive plugin updates and is migrated from the repo checkout once.
STATE_FILES = (
    "bridge-token.txt", "bridge-port.txt", "relay-url.txt", "relay-token.txt", "bootstrap-key.txt",
    "fcm-service-account.json", "fcm-client-config.json", "cloudflared-token.txt",
    "bridge-tunnel-url.txt", "device_token.txt", "fcm_devices.json",
    "trusted-devices.json", "pc-device-id.txt",
)


def bundle_files() -> list[tuple[Path, Path]]:
    """PC Bridge code bundled INTO the plugin: (source file, path relative to the plugin root)."""
    pc = REPO_ROOT / "pc"
    if not (pc / "bridge_server.py").is_file():
        return []
    out: list[tuple[Path, Path]] = []
    for path in sorted(pc.iterdir()):
        if (path.is_file() and path.suffix.lower() in BUNDLE_PC_SUFFIXES
                and not path.name.startswith("test_") and not path.name.startswith("~")):
            out.append((path, Path("pc") / path.name))
    for name in BUNDLE_RELAY_FILES:
        f = REPO_ROOT / "relay" / name
        if f.is_file():
            out.append((f, Path("relay") / name))
    tpl = REPO_ROOT / "templates"
    if tpl.is_dir():
        for f in sorted(tpl.glob("*.json")):
            out.append((f, Path("templates") / f.name))
    return out


def migrate_state(target: Path) -> list[str]:
    """Copy bridge runtime state from the repo checkout when the plugin copy has none (keeps pairing valid)."""
    moved: list[str] = []
    src_dir = REPO_ROOT / "pc"
    dst_dir = target / "pc"
    if not src_dir.is_dir() or src_dir.resolve() == dst_dir.resolve():
        return moved
    dst_dir.mkdir(parents=True, exist_ok=True)
    for name in STATE_FILES:
        src, dst = src_dir / name, dst_dir / name
        if src.is_file() and not dst.exists():
            shutil.copy2(src, dst)
            try:
                os.chmod(dst, 0o600)
            except OSError:
                pass
            moved.append(name)
    return moved


def find_sibling_conflicts(target: Path) -> list[Path]:
    parent = target.parent
    if not parent.is_dir():
        return []
    conflicts = []
    for entry in sorted(parent.iterdir()):
        if not entry.is_dir() or entry == target:
            continue
        if read_plugin_name(entry) == PLUGIN_NAME:
            conflicts.append(entry)
    return conflicts


def validate_source(source: Path) -> list[Path]:
    if not source.is_dir():
        raise RuntimeError(f"source directory not found: {source}")
    name = read_plugin_name(source)
    if name is None:
        raise RuntimeError(f"source plugin.json missing or unreadable: {source / 'plugin.json'}")
    if name != PLUGIN_NAME:
        raise RuntimeError(f"source plugin.json name is {name!r}, expected {PLUGIN_NAME!r}")
    return whitelist_files(source)


def print_plan(source: Path, target: Path, mode: str, files: list[Path],
               conflicts: list[str], action: str) -> None:
    print(f"action: {action}")
    print(f"source: {source}")
    print(f"target: {target}")
    if action != "uninstall":
        print(f"mode: {mode}")
        print("files to copy:")
        for path in files:
            print(f"  {path.relative_to(source).as_posix()}")
        for _src, rel in bundle_files():
            print(f"  {rel.as_posix()}  (bundled PC Bridge)")
    else:
        print("target kind: " + ("link" if is_link(target) else "directory"))
    print(f"status: {'CONFLICT' if conflicts else 'OK'}")
    for item in conflicts:
        print(f"  conflict: {item}")
    if action != "uninstall" and not conflicts:
        checked = [n for n in KNOWN_NEIGHBORS if (target.parent / n).exists()]
        print(f"known neighbors present (no conflict): {', '.join(checked) if checked else 'none'}")


def copy_install(source: Path, target: Path, files: list[Path]) -> None:
    target.mkdir(parents=True, exist_ok=True)
    for path in files:
        dest = target / path.relative_to(source)
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(path, dest)
    bundled = bundle_files()
    for src, rel in bundled:
        dest = target / rel
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copy2(src, dest)
    if bundled:
        moved = migrate_state(target)
        print(f"bundled PC Bridge: {len(bundled)} files (pc/, relay/, templates/)"
              + (f"; migrated state: {', '.join(moved)}" if moved else ""))
    name = read_plugin_name(target)
    if name != PLUGIN_NAME:
        raise RuntimeError(f"post-copy verification failed for {target / 'plugin.json'}")


def symlink_install(source: Path, target: Path, files: list[Path]) -> None:
    target.parent.mkdir(parents=True, exist_ok=True)
    try:
        os.symlink(str(source), str(target), target_is_directory=True)
        name = read_plugin_name(target)
        if name != PLUGIN_NAME:
            raise RuntimeError(f"symlink verification failed for {target}")
        print("symlink created")
        return
    except OSError as exc:
        print(f"symlink failed ({exc}); falling back to copy")
        copy_install(source, target, files)
        print("fallback copy complete")


def junction_install(source: Path, target: Path, files: list[Path]) -> None:
    if os.name != "nt":
        symlink_install(source, target, files)
        return
    target.parent.mkdir(parents=True, exist_ok=True)
    cmd = os.environ.get("COMSPEC", "cmd.exe")
    result = subprocess.run(
        [cmd, "/c", "mklink", "/J", str(target), str(source)],
        capture_output=True,
        text=True,
        errors="replace",
        check=False,
    )
    if result.returncode == 0:
        name = read_plugin_name(target)
        if name != PLUGIN_NAME:
            raise RuntimeError(f"junction verification failed for {target}")
        print("junction created")
        return
    reason = (result.stderr or result.stdout or "unknown error").strip()
    print(f"junction failed ({reason}); falling back to copy")
    copy_install(source, target, files)
    print("fallback copy complete")


def uninstall(target: Path) -> None:
    if is_link(target):
        try:
            if target.is_symlink() and not is_junction(target):
                os.unlink(target)
            else:
                os.rmdir(target)
        except OSError:
            if os.name != "nt":
                raise
            cmd = os.environ.get("COMSPEC", "cmd.exe")
            result = subprocess.run(
                [cmd, "/c", "rmdir", str(target)],
                capture_output=True,
                text=True,
                check=False,
            )
            if result.returncode != 0:
                raise RuntimeError(
                    f"failed to remove link {target}: "
                    f"{(result.stderr or result.stdout or 'unknown error').strip()}"
                )
        print(f"removed link: {target}")
    elif target.is_dir():
        if is_link(target):
            raise RuntimeError(f"refusing to recursively delete a link: {target}")
        if read_plugin_name(target) != PLUGIN_NAME:
            raise RuntimeError(f"refusing to delete non-{PLUGIN_NAME} directory: {target}")
        shutil.rmtree(target)
        print(f"removed directory: {target}")
    else:
        raise RuntimeError(f"target is not a directory: {target}")


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=f"Install/uninstall {PLUGIN_NAME} plugin")
    parser.add_argument("--dry-run", action="store_true", help="print the plan only, write nothing")
    parser.add_argument("--mode", choices=("copy", "junction", "symlink"), default="copy")
    parser.add_argument("--uninstall", action="store_true")
    parser.add_argument("--update", action="store_true",
                        help="re-sync code into an existing copy install (runtime state is preserved)")
    parser.add_argument("--source", type=Path, default=DEFAULT_SOURCE)
    parser.add_argument("--target", type=Path, default=DEFAULT_TARGET)
    args = parser.parse_args(argv)

    source = args.source.expanduser()
    target = absolute_no_follow(args.target)

    try:
        if args.uninstall:
            exists = is_link(target) or target.exists()
            conflicts = []
            if not exists:
                conflicts.append(f"target does not exist: {target}")
            elif read_plugin_name(target) != PLUGIN_NAME:
                conflicts.append(
                    f"target plugin.json is missing or not {PLUGIN_NAME!r}: {target}"
                )
            if args.dry_run:
                print_plan(source, target, args.mode, [], conflicts, "uninstall")
                return 0
            if conflicts:
                for item in conflicts:
                    print(f"error: {item}", file=sys.stderr)
                return 1
            uninstall(target)
            return 0

        files = validate_source(source)
        conflicts = []
        updating = args.update and target.is_dir() and not is_link(target) and read_plugin_name(target) == PLUGIN_NAME
        if not updating and (is_link(target) or target.exists()):
            conflicts.append(f"target already exists (already installed or conflict): {target}")
        conflicts.extend(
            f"another directory declares name={PLUGIN_NAME!r}: {p}"
            for p in find_sibling_conflicts(target)
        )
        if args.dry_run:
            print_plan(source, target, args.mode, files, conflicts, "install")
            return 0
        if conflicts:
            for item in conflicts:
                print(f"error: {item}", file=sys.stderr)
            return 1

        if args.mode == "junction":
            junction_install(source, target, files)
        elif args.mode == "symlink":
            symlink_install(source, target, files)
        else:
            copy_install(source, target, files)
            print(f"installed {len(files)} files to {target}")
            autostart_script = target / "pc" / "bridge_autostart.py"
            if autostart_script.is_file():
                try:
                    subprocess.run(
                        [sys.executable, str(autostart_script), "--install-startup"],
                        check=False,
                        timeout=20,
                    )
                except Exception as exc:
                    print(f"notice: guardian setup skipped: {exc}", file=sys.stderr)
        return 0
    except (OSError, RuntimeError) as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    sys.exit(main())
