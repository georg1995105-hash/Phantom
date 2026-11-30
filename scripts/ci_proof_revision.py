#!/usr/bin/env python3
"""Allow reviewed test-only repairs while keeping the exact signed app source."""
import argparse
import json
import re
import subprocess


ALLOWED = {
    ".github/workflows/modern-device-proof.yml",
    "scripts/ci_proof_revision.py", "scripts/ci_avd_preflight.sh",
    "scripts/ci_device_ready.py", "scripts/ci_legacy_vpn.py",
    "scripts/ci_ota_install.py", "scripts/ci_endpoint_proof.py",
    "scripts/ci_upgrade.py", "scripts/ci_tablet.py", "scripts/ci_tv.py",
    "scripts/ci_qr_camera.sh", "scripts/ci_protocol_peers.py",
    "scripts/ci_endpoint_fixture.sh",
    "scripts/ci_geo_assets_proof.py",
    "scripts/ci_upgrade_support.py", "scripts/test_ci_upgrade_support.py",
    "scripts/ci_lockdown_proof.py", "scripts/ci_tv_install_source.py",
}


def verify(source, proof):
    assert all(re.fullmatch(r"[0-9a-f]{40}", value) for value in (source, proof)), "Exact commit SHAs required"
    def git(*args):
        return subprocess.check_output(["git", *args])
    assert git("rev-parse", "HEAD").decode().strip() == proof, "Wrong proof checkout"
    for revision in (source, proof):
        assert git("rev-parse", revision + "^{commit}").decode().strip() == revision
    paths = [path.decode() for path in git("diff", "--no-renames", "--name-only", "-z", source, proof).split(b"\0") if path]
    unexpected = set(paths) - ALLOWED
    assert not unexpected, "Proof revision changes non-harness files: " + repr(sorted(unexpected))
    # This independent tree identity also rejects app changes hidden by renames.
    assert git("rev-parse", source + ":app") == git("rev-parse", proof + ":app"), "Signed application source changed"
    return {"signed_source": source, "proof_source": proof, "harness_changes": paths,
            "application_tree_identical": True}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--source", required=True)
    parser.add_argument("--proof", required=True)
    args = parser.parse_args()
    print(json.dumps(verify(args.source, args.proof), sort_keys=True))

