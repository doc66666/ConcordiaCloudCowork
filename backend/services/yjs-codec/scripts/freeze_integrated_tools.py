"""Snapshot integration scripts before starting services; never execute a workload.

The lifecycle retains the returned manifest and digest in memory. Verification
checks both original sources and read-only copies, so editing either invalidates
the run. node_modules is deliberately shared, not claimed to be content-frozen.
"""
import hashlib
import json
import os
import pathlib
import stat


def digest_file(path):
    if not stat.S_ISREG(path.lstat().st_mode):
        raise RuntimeError("Tool must be a regular, non-symlink file: " + str(path))
    return hashlib.sha256(path.read_bytes()).hexdigest()


def source_inventory(base):
    scripts = base / "repo/backend/services/yjs-codec/scripts"
    sources = {
        "integrated-phase.sh": base / "tools/integrated-phase.sh",
        "cluster-load.mjs": scripts / "cluster-load.mjs",
        "experiment-router.mjs": scripts / "experiment-router.mjs",
        "check-cloud-result.mjs": scripts / "check-cloud-result.mjs",
        "cloud-acceptance.mjs": scripts / "cloud-acceptance.mjs",
        "cloud-driver-comparison.mjs": scripts / "cloud-driver-comparison.mjs",
    }
    sharded = sorted((scripts / "sharded").glob("*.mjs"))
    if not sharded or not any(p.name == "cluster-load-sharded.mjs" for p in sharded):
        raise RuntimeError("Missing sharded tool inventory")
    sources.update({"sharded/" + path.name: path for path in sharded})
    return sources


def guard_inventory(base):
    codec = base / "repo/backend/services/yjs-codec"
    tests = base / "repo/backend/services/collaboration-service/src/test"
    java = sorted(tests.rglob("*.java"))
    if not java:
        raise RuntimeError("Missing collaboration Java test/fixture source inventory")
    return [
        *[codec / "scripts" / name for name in
          ("run-integrated-lifecycle.py", "run-integrated-check.py", "freeze_integrated_tools.py")],
        codec / "package.json", codec / "package-lock.json", *java,
        *[p for service in (base / "repo/backend/services").iterdir() if service.is_dir()
          for p in (service / "src").rglob("*") if p.is_file()],
        *[p for p in (codec / "src").rglob("*") if p.is_file()],
        *[p for p in (base / "repo").rglob("pom.xml") if "target" not in p.parts],
        base / "tools/integrated-phase.sh", codec / "scripts/run-cloud-driver-round.sh",
        codec / "scripts/run-revalidation-protected.py",
        *[s for s in (codec / "scripts").glob("*revalidation*") if s.is_file()],
    ]


def freeze_tools(base, run_directory):
    base = base.resolve()
    root = run_directory / "frozen-tools"
    root.mkdir(exist_ok=False)
    (root / "sharded").mkdir()
    dependencies = base / "repo/backend/services/yjs-codec/node_modules"
    if not dependencies.is_dir():
        raise RuntimeError("Existing codec node_modules is required; never install during a run")
    sources = source_inventory(base)
    entries = []
    for name, source in sources.items():
        before = digest_file(source)
        payload = source.read_bytes()
        target = root / name
        with target.open("xb") as output:
            output.write(payload)
        target.chmod(0o444)
        if hashlib.sha256(payload).hexdigest() != before or digest_file(source) != before:
            raise RuntimeError("Source changed during freeze: " + str(source))
        entries.append({"path": name, "source": str(source), "sha256": before,
                        "bytes": len(payload)})
    (root / "node_modules").symlink_to(dependencies, target_is_directory=True)
    # These Python programs are already loaded, but prohibit editing their
    # on-disk sources too while a supervised run is active.
    guards = guard_inventory(base)
    manifest = {
        "version": 1, "base": str(base), "root": str(root),
        "files": entries,
        "guard_sources": [{"source": str(p), "sha256": digest_file(p)} for p in guards],
        "node_modules_link": str(dependencies),
        "node_modules_resolved": str(dependencies.resolve(strict=True)),
        "dependency_policy": "Shared installed dependencies; do not edit/install during a run.",
    }
    encoded = (json.dumps(manifest, indent=2, sort_keys=True) + "\n").encode()
    with (root / "sha256-manifest.json").open("xb") as output:
        output.write(encoded)
    (root / "sha256-manifest.json").chmod(0o444)
    (root / "sharded").chmod(0o555)
    root.chmod(0o555)
    snapshot = {"manifest": manifest, "manifest_sha256": hashlib.sha256(encoded).hexdigest()}
    verify_tools(snapshot)
    return snapshot


def verify_tools(snapshot):
    manifest = snapshot["manifest"]
    root = pathlib.Path(manifest["root"])
    if root.is_symlink() or not root.is_dir() or (root / "sharded").is_symlink():
        raise RuntimeError("Frozen tool directory changed")
    if digest_file(root / "sha256-manifest.json") != snapshot["manifest_sha256"]:
        raise RuntimeError("Frozen SHA256 manifest changed")
    sources = source_inventory(pathlib.Path(manifest["base"]))
    expected = {item["path"]: item for item in manifest["files"]}
    if set(sources) != set(expected):
        raise RuntimeError("Source tool inventory changed during execution")
    expected_paths = set(expected) | {"sha256-manifest.json", "node_modules", "sharded"}
    actual_paths = set()
    for directory, directories, files in os.walk(root, followlinks=False):
        for name in directories + files:
            actual_paths.add((pathlib.Path(directory) / name).relative_to(root).as_posix())
    if actual_paths != expected_paths:
        raise RuntimeError("Frozen tool inventory changed during execution")
    for name, item in expected.items():
        if str(sources[name]) != item["source"] or digest_file(sources[name]) != item["sha256"]:
            raise RuntimeError("Tool source changed during execution: " + item["source"])
        if digest_file(root / name) != item["sha256"]:
            raise RuntimeError("Frozen tool changed during execution: " + name)
    if {str(p) for p in guard_inventory(pathlib.Path(manifest["base"]))} != \
            {item["source"] for item in manifest["guard_sources"]}:
        raise RuntimeError("Guarded Java/tool source inventory changed during execution")
    for item in manifest["guard_sources"]:
        if digest_file(pathlib.Path(item["source"])) != item["sha256"]:
            raise RuntimeError("Guarded source/dependency definition changed: " + item["source"])
    link = root / "node_modules"
    if not link.is_symlink() or os.readlink(link) != manifest["node_modules_link"] or \
            str(link.resolve(strict=True)) != manifest["node_modules_resolved"] or not link.is_dir():
        raise RuntimeError("Frozen dependency link changed")
