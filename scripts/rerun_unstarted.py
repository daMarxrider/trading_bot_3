#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Start the jobs of a workflow run again that GitHub cancelled because it had no machine for them (#371, #393).

    python3 scripts/rerun_unstarted.py RUN_ID        (.github/workflows/rerun.yml)

``--wait``: until the run has ended, up to 35 minutes; ``--dry-run``: only say what would happen.

Only when every unsuccessful job is one of those, at most MAX_ATTEMPTS times, and only for the newest release or the
newest run of a branch: a test or build that ran and failed stays failed.
"""
from __future__ import annotations

import json
import os
import re
import subprocess
import sys
import time

MAX_ATTEMPTS = 4
NO_MACHINE = "not acquired by Runner"
WAIT_SECONDS = 35 * 60


def reason_not_to(run: dict, jobs: list[dict], messages: dict[int, list[str]], newest: str | int | None) -> str | None:
    """Why ``run`` must not be started again, or None when it should be. ``messages`` are GitHub's annotations by job id;
    ``newest`` is the newest version tag for a release run, the id of the branch's newest run for any other."""
    if run["run_attempt"] >= MAX_ATTEMPTS:
        return f"attempt {run['run_attempt']} was the last one"
    lost = [j for j in jobs if j["conclusion"] not in ("success", "skipped", "neutral")]
    if not lost:
        return "no job was lost"
    for job in lost:
        if job["steps"] or not any(NO_MACHINE in m for m in messages.get(job["id"], [])):
            return f"{job['name']} ended for another reason ({job['conclusion']})"
    if newest != (run["head_branch"] if run["name"] == "release" else run["id"]):
        return "there is a newer one"
    return None


def newest_tag(tags: list[str]) -> str | None:
    versions = [t for t in tags if re.fullmatch(r"v\d+\.\d+\.\d+", t)]
    return max(versions, key=lambda t: tuple(map(int, t[1:].split("."))), default=None)


def api(path: str, *args: str):
    out = subprocess.run(["gh", "api", f"repos/{os.environ['GITHUB_REPOSITORY']}/{path}", *args],
                         check=True, capture_output=True, encoding="utf-8").stdout
    return json.loads(out) if out.strip() else None


def ended(run_id: int, seconds: float) -> dict:
    """The run once it has ended, at most ``seconds`` from now; raises when it has not by then."""
    until = time.monotonic() + seconds
    while (run := api(f"actions/runs/{run_id}"))["status"] != "completed":
        if time.monotonic() >= until:
            raise SystemExit(f"run {run_id} has not ended: {run['status']}")
        time.sleep(15)
    return run


def main(run_id: int) -> None:
    run = ended(run_id, WAIT_SECONDS if "--wait" in sys.argv else 0)
    jobs = api(f"actions/runs/{run_id}/jobs?per_page=100")["jobs"]
    messages = {j["id"]: [a["message"] for a in api(f"check-runs/{j['id']}/annotations")]
                for j in jobs if j["conclusion"] == "cancelled"}
    if run["name"] == "release":
        newest = newest_tag([r["ref"].removeprefix("refs/tags/") for r in api("git/matching-refs/tags/v")])
    else:
        runs = api(f"actions/workflows/{run['workflow_id']}/runs", "--method", "GET", "-f", f"branch={run['head_branch']}",
                   "-F", "per_page=1")["workflow_runs"]
        newest = runs[0]["id"] if runs else None
    if reason := reason_not_to(run, jobs, messages, newest):
        print(f"{run['name']} run {run_id} is not started again: {reason}")
        return
    if "--dry-run" not in sys.argv:
        api(f"actions/runs/{run_id}/rerun-failed-jobs", "--method", "POST")
    print(f"{run['name']} run {run_id}: started again what never got a machine (attempt {run['run_attempt'] + 1})")


if __name__ == "__main__":
    main(int(sys.argv[1]))
