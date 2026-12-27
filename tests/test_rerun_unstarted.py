# SPDX-License-Identifier: GPL-3.0-or-later
"""CI starts jobs again only when GitHub had no machine for them (#371, #393)."""
import importlib.util
from pathlib import Path

import pytest

SCRIPT = Path(__file__).parent.parent / "scripts" / "rerun_unstarted.py"
spec = importlib.util.spec_from_file_location("rerun_unstarted", SCRIPT)
rerun = importlib.util.module_from_spec(spec)
spec.loader.exec_module(rerun)

NO_MACHINE = {7: ["The job was not acquired by Runner of type hosted even after multiple attempts"]}


def a_run(**changes):
    return {"id": 1, "name": "tests", "head_branch": "fix/x", "run_attempt": 1} | changes


def a_job(**changes):
    return {"id": 7, "name": "pytest (macos-latest)", "conclusion": "cancelled", "steps": []} | changes


GREEN = a_job(id=8, name="pytest", conclusion="success", steps=[{"name": "Test"}])


def test_a_job_that_never_got_a_machine_is_started_again():
    assert rerun.reason_not_to(a_run(), [GREEN, a_job()], NO_MACHINE, newest=1) is None


def test_the_newest_release_is_started_again():
    run = a_run(name="release", head_branch="v2.57.2")
    jobs = [a_job(), a_job(id=9, name="release", conclusion="skipped")]
    assert rerun.reason_not_to(run, jobs, NO_MACHINE, newest="v2.57.2") is None


@pytest.mark.parametrize("run, jobs, messages, newest, reason", [
    pytest.param(a_run(), [a_job(conclusion="failure", steps=[{"name": "Test"}])], {}, 1, "another reason", id="a failed test"),
    pytest.param(a_run(), [a_job(), a_job(id=8, conclusion="failure", steps=[{"name": "Test"}])], NO_MACHINE, 1,
                 "another reason", id="a failed test beside it"),
    pytest.param(a_run(), [a_job()], {7: ["Canceling since a higher priority waiting request exists"]}, 1,
                 "another reason", id="cancelled by a newer push"),
    pytest.param(a_run(), [a_job(steps=[{"name": "Test"}])], NO_MACHINE, 1, "another reason", id="stopped while running"),
    pytest.param(a_run(run_attempt=4), [a_job()], NO_MACHINE, 1, "the last one", id="too many attempts"),
    pytest.param(a_run(), [a_job()], NO_MACHINE, 2, "a newer one", id="an older run of the branch"),
    pytest.param(a_run(name="release", head_branch="v2.57.1"), [a_job()], NO_MACHINE, "v2.57.2", "a newer one",
                 id="a superseded release"),
    pytest.param(a_run(), [GREEN], {}, 1, "no job was lost", id="nothing to do"),
])
def test_everything_else_stays_as_it_ended(run, jobs, messages, newest, reason):
    assert reason in rerun.reason_not_to(run, jobs, messages, newest)


def test_versions_are_compared_as_numbers():
    assert rerun.newest_tag(["v2.9.0", "v2.57.2", "v2.57.10", "v3-beta"]) == "v2.57.10"


@pytest.fixture
def answers(monkeypatch):
    """The states GitHub reports one after the other; the clock moves with every sleep."""
    states, clock = [], [0.0]
    monkeypatch.setattr(rerun, "api", lambda path, *args: {"id": 5, "status": states.pop(0) if len(states) > 1 else states[0]})
    monkeypatch.setattr(rerun.time, "monotonic", lambda: clock[0])
    monkeypatch.setattr(rerun.time, "sleep", lambda s: clock.__setitem__(0, clock[0] + s))
    return states


def test_it_waits_until_the_run_has_ended(answers):
    answers += ["in_progress", "queued", "completed"]
    assert rerun.ended(5, 60)["status"] == "completed"


def test_a_run_that_does_not_end_is_left_alone(answers):
    answers += ["in_progress"]
    with pytest.raises(SystemExit, match="run 5 has not ended"):
        rerun.ended(5, 60)
