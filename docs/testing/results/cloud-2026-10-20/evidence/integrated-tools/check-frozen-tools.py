#!/usr/bin/env python3
"""Filesystem-only freeze checks. Run under the outer supervisor; no services."""
import json
import pathlib
import shutil
import sys

sys.dont_write_bytecode = True
base = pathlib.Path(sys.argv[1]).resolve()
output = pathlib.Path(sys.argv[2]).resolve()
output.mkdir(parents=True, exist_ok=False)
sys.path.insert(0, str(base / "repo/backend/services/yjs-codec/scripts"))
from freeze_integrated_tools import freeze_tools, guard_inventory, source_inventory, verify_tools

sources = set(source_inventory(base).values()) | set(guard_inventory(base))
results = []
for case in ("unchanged", "source", "frozen", "java", "lockfile", "inventory",
             "manifest", "dependency-link", "duplicate-run"):
    fake = output / case / "base"
    for source in sources:
        target = fake / source.relative_to(base)
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(source, target)
    codec = fake / "repo/backend/services/yjs-codec"
    (codec / "node_modules").mkdir()
    run = fake / "run"
    run.mkdir()
    snapshot = freeze_tools(fake, run)
    frozen = run / "frozen-tools"
    if case == "unchanged":
        verify_tools(snapshot)
        results.append({"case": case, "passed": True})
        continue
    if case == "duplicate-run":
        try:
            freeze_tools(fake, run)
        except FileExistsError:
            results.append({"case": case, "passed": True})
            continue
        raise AssertionError("Existing frozen run was reused")
    target = {
        "source": fake / "tools/integrated-phase.sh",
        "frozen": frozen / "cluster-load.mjs",
        "java": next((fake / "repo/backend/services/collaboration-service/src/test").rglob("*.java")),
        "lockfile": codec / "package-lock.json",
        "inventory": codec / "scripts/sharded/added-during-run.mjs",
        "manifest": frozen / "sha256-manifest.json",
        "dependency-link": frozen / "node_modules",
    }[case]
    if case == "dependency-link":
        frozen.chmod(0o755)
        target.unlink()
        target.symlink_to(codec / "scripts", target_is_directory=True)
    else:
        if target.exists():
            target.chmod(0o644)
        with target.open("ab") as handle:
            handle.write(b"\n/* intentional self-check mutation */\n")
    if case == "source":
        assert (frozen / "integrated-phase.sh").read_bytes() != target.read_bytes()
    try:
        verify_tools(snapshot)
    except (RuntimeError, OSError) as error:
        results.append({"case": case, "passed": True, "rejection": str(error)})
    else:
        raise AssertionError("Mutation was accepted: " + case)
(output / "result.json").write_text(json.dumps(results, indent=2) + "\n")
print(json.dumps({"passed": True, "cases": len(results), "output": str(output)}))
