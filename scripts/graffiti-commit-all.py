#!/usr/bin/env python3
"""
Commit, push, and sync submodule pointers across R3, GraffitiCore, and Graffiti-Android.

Reads optional `graffitiCoreDir` and `r3Dir` overrides from `local.properties`
(matching `app/build.gradle.kts`), otherwise uses `external/GraffitiCore` and `external/R3`.
"""

from __future__ import annotations

import argparse
import subprocess
import sys
from pathlib import Path

ROOT_DIR = Path(__file__).resolve().parent.parent


def unescape_properties_value(value: str) -> str:
    out: list[str] = []
    i = 0
    while i < len(value):
        ch = value[i]
        if ch == "\\" and i + 1 < len(value):
            nxt = value[i + 1]
            if nxt == "n":
                out.append("\n")
            elif nxt == "t":
                out.append("\t")
            elif nxt == "r":
                out.append("\r")
            else:
                out.append(nxt)
            i += 2
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def load_local_properties(path: Path) -> dict[str, str]:
    props: dict[str, str] = {}
    if not path.is_file():
        return props
    for raw_line in path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or line.startswith("!"):
            continue
        sep_idx = -1
        i = 0
        while i < len(line):
            if line[i] == "\\":
                i += 2
                continue
            if line[i] in ("=", ":"):
                sep_idx = i
                break
            i += 1
        if sep_idx == -1:
            continue
        key = unescape_properties_value(line[:sep_idx].strip())
        val = unescape_properties_value(line[sep_idx + 1 :].strip())
        props[key] = val
    return props


def resolve_repo_dir(props: dict[str, str], prop_name: str, default_rel: str) -> Path:
    configured = props.get(prop_name, "").strip()
    if configured:
        p = Path(configured)
        return p if p.is_absolute() else (ROOT_DIR / p).resolve()
    return (ROOT_DIR / default_rel).resolve()


def run_git(repo: Path, args: list[str], *, check: bool = True, capture: bool = True) -> subprocess.CompletedProcess[str]:
    return subprocess.run(
        ["git", "-C", str(repo), *args],
        check=check,
        text=True,
        capture_output=capture,
    )


def get_branch(repo: Path) -> str:
    res = run_git(repo, ["branch", "--show-current"])
    return res.stdout.strip()


def get_status_lines(repo: Path) -> list[str]:
    res = run_git(repo, ["status", "--short"])
    return [line for line in res.stdout.splitlines() if line.strip()]


def get_ahead_behind(repo: Path, branch: str) -> tuple[int, int]:
    if not branch:
        return 0, 0
    res = run_git(repo, ["rev-list", "--left-right", "--count", "HEAD...@{u}"], check=False)
    if res.returncode != 0:
        return 0, 0
    parts = res.stdout.strip().split()
    if len(parts) != 2:
        return 0, 0
    try:
        return int(parts[0]), int(parts[1])
    except ValueError:
        return 0, 0


def fetch_origin(name: str, repo: Path, *, dry_run: bool) -> None:
    if not (repo / ".git").exists():
        return
    if dry_run:
        return
    res = run_git(repo, ["fetch", "--quiet", "origin"], check=False)
    if res.returncode != 0:
        print(f"  [WARN] Could not fetch origin for {name}: {res.stderr.strip()}")


def print_repo_summary(name: str, repo: Path) -> tuple[str, list[str], int, int]:
    if not (repo / ".git").exists():
        print(f"  [MISSING] {name}: {repo}")
        return "", [], 0, 0
    branch = get_branch(repo)
    status = get_status_lines(repo)
    ahead, behind = get_ahead_behind(repo, branch)
    branch_label = branch if branch else "DETACHED HEAD"
    flags = []
    if status:
        flags.append(f"{len(status)} changed")
    if ahead:
        flags.append(f"ahead {ahead}")
    if behind:
        flags.append(f"behind {behind}")
    state = ", ".join(flags) if flags else "clean"
    print(f"  {name} ({repo}) [{branch_label}] — {state}")
    for line in status:
        print(f"      {line}")
    return branch, status, ahead, behind


def confirm(prompt: str, assume_yes: bool) -> bool:
    if assume_yes:
        return True
    reply = input(f"{prompt} [y/N]: ").strip().lower()
    return reply in ("y", "yes")


def sync_repo(
    name: str,
    repo: Path,
    *,
    message: str | None,
    pull: bool,
    push: bool,
    dry_run: bool,
    assume_yes: bool,
) -> bool:
    """Pulls if behind, commits any dirty files, and pushes if ahead. Returns True if repo is synced."""
    if not (repo / ".git").exists():
        print(f"[SKIP] {name} not found at {repo}")
        return False

    branch = get_branch(repo)
    status = get_status_lines(repo)
    ahead, behind = get_ahead_behind(repo, branch)

    if not status and ahead == 0 and behind == 0:
        print(f"[OK] {name}: clean and up to date.")
        return True

    if not branch:
        print(f"[ERROR] {name} ({repo}) is in detached HEAD state. Check out a branch first.")
        sys.exit(1)

    if pull and behind > 0:
        if ahead > 0:
            print(f"[ERROR] {name} ({repo}) has diverged (ahead {ahead}, behind {behind}). Rebase/merge manually.")
            sys.exit(1)
        if status:
            print(f"[ERROR] {name} ({repo}) is behind by {behind} commit(s) and has uncommitted changes. Pull/rebase manually.")
            sys.exit(1)
        print(f"\n[{name}] Pulling {behind} commit(s) on {branch} (--ff-only)...")
        if dry_run:
            print(f"  DRY-RUN: git -C \"{repo}\" pull --ff-only origin {branch}")
            behind = 0
        else:
            if not confirm(f"Pull {behind} commit(s) into {name}?", assume_yes):
                print(f"[SKIP] Skipped pulling {name}.")
                return False
            run_git(repo, ["pull", "--ff-only", "origin", branch], capture=False)
            behind = 0

    if status:
        msg = message
        if not msg:
            msg = input(f"Commit message for {name} (leave empty to skip commit): ").strip()
        if msg:
            print(f"\n[{name}] Staging and committing {len(status)} change(s) on {branch}...")
            if dry_run:
                print(f"  DRY-RUN: git -C \"{repo}\" add -A")
                print(f"  DRY-RUN: git -C \"{repo}\" commit -m \"{msg}\"")
                ahead += 1
            else:
                if not confirm(f"Commit all changes in {name} with message \"{msg}\"?", assume_yes):
                    print(f"[SKIP] Skipped committing {name}.")
                    return False
                run_git(repo, ["add", "-A"], capture=False)
                run_git(repo, ["commit", "-m", msg], capture=False)
                ahead += 1
        else:
            print(f"[SKIP] Skipped committing {name}.")
            if ahead == 0:
                return False

    if push and ahead > 0:
        print(f"[{name}] Pushing {branch} to origin...")
        if dry_run:
            print(f"  DRY-RUN: git -C \"{repo}\" push origin {branch}")
        else:
            run_git(repo, ["push", "origin", branch], capture=False)
        return True

    return ahead == 0 and behind == 0


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Pull, commit, push, and sync submodule pointers for R3, GraffitiCore, and Graffiti-Android."
    )
    parser.add_argument("-m", "--message", help="Commit message to reuse across all dirty repos.")
    parser.add_argument("--dry-run", action="store_true", help="Print actions without modifying any repo.")
    parser.add_argument("--no-pull", action="store_true", help="Skip fetching and fast-forward pulling.")
    parser.add_argument("--no-push", action="store_true", help="Commit locally without pushing.")
    parser.add_argument(
        "--no-submodules",
        action="store_true",
        help="Do not run `git submodule update --remote` in Graffiti-Android.",
    )
    parser.add_argument("-y", "--yes", action="store_true", help="Skip confirmation prompts.")
    args = parser.parse_args()

    props = load_local_properties(ROOT_DIR / "local.properties")
    r3_dir = resolve_repo_dir(props, "r3Dir", "external/R3")
    core_dir = resolve_repo_dir(props, "graffitiCoreDir", "external/GraffitiCore")

    pull = not args.no_pull
    push = not args.no_push

    if pull:
        if args.dry_run:
            print("DRY-RUN: skipping `git fetch origin` (ahead/behind reflects last fetch).")
        else:
            print("Fetching origin for all repos...")
            fetch_origin("R3", r3_dir, dry_run=False)
            fetch_origin("GraffitiCore", core_dir, dry_run=False)
            fetch_origin("Graffiti-Android", ROOT_DIR, dry_run=False)

    print("Repository status:")
    print_repo_summary("R3", r3_dir)
    print_repo_summary("GraffitiCore", core_dir)
    print_repo_summary("Graffiti-Android", ROOT_DIR)

    # 1. Sync (pull / commit / push) dependency repos first so their commits exist on origin.
    r3_synced = sync_repo(
        "R3", r3_dir, message=args.message, pull=pull, push=push, dry_run=args.dry_run, assume_yes=args.yes
    )
    core_synced = sync_repo(
        "GraffitiCore", core_dir, message=args.message, pull=pull, push=push, dry_run=args.dry_run, assume_yes=args.yes
    )

    # 2. Update submodule pointers in Graffiti-Android to match origin if deps are synced/pushed.
    if not args.no_submodules:
        submodules_to_update: list[str] = []
        if r3_synced and r3_dir != (ROOT_DIR / "external/R3").resolve():
            submodules_to_update.append("external/R3")
        if core_synced and core_dir != (ROOT_DIR / "external/GraffitiCore").resolve():
            submodules_to_update.append("external/GraffitiCore")

        if submodules_to_update and push:
            print(f"\n[Graffiti-Android] Updating submodule pointer(s): {', '.join(submodules_to_update)}")
            if args.dry_run:
                print(f"  DRY-RUN: git -C \"{ROOT_DIR}\" submodule update --remote {' '.join(submodules_to_update)}")
            else:
                run_git(ROOT_DIR, ["submodule", "update", "--remote", *submodules_to_update], capture=False)
        elif submodules_to_update and not push:
            print("\n[INFO] Skipping submodule pointer update because --no-push was specified.")

    # 3. Sync (pull / commit / push) Graffiti-Android (app changes + any bumped submodule pointers).
    sync_repo(
        "Graffiti-Android",
        ROOT_DIR,
        message=args.message,
        pull=pull,
        push=push,
        dry_run=args.dry_run,
        assume_yes=args.yes,
    )
    print("\nDone.")
    return 0


if __name__ == "__main__":
    try:
        raise SystemExit(main())
    except subprocess.CalledProcessError as exc:
        print(f"\n[ERROR] Command failed with exit code {exc.returncode}: {' '.join(exc.cmd)}", file=sys.stderr)
        raise SystemExit(exc.returncode)
