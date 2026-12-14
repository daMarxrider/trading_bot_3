# SPDX-License-Identifier: GPL-3.0-or-later
"""The version a source checkout reports: from the nearest git tag, not the stale number in __init__.py."""

import shutil
import subprocess

import pytest

from tradebot import source_version
from tradebot.updater import is_newer

pytestmark = pytest.mark.skipif(shutil.which("git") is None, reason="needs git")


def git(repo, *args):
    subprocess.run(["git", "-c", "user.name=t", "-c", "user.email=t@t", "-c", "commit.gpgsign=false",
                    "-c", "tag.gpgsign=false", *args], cwd=repo, check=True, capture_output=True)


@pytest.fixture
def repo(tmp_path):
    git(tmp_path, "init", "-q")
    (tmp_path / "f.txt").write_text("a")
    git(tmp_path, "add", "f.txt")
    git(tmp_path, "commit", "-qm", "first")
    return tmp_path


def commit(repo, text):
    (repo / "f.txt").write_text(text)
    git(repo, "commit", "-qam", text)


def test_on_a_tag_it_is_the_tag(repo):
    git(repo, "tag", "v2.48.2")
    assert source_version(repo, "1.1.0") == "2.48.2"


def test_commits_past_the_tag_are_counted(repo):
    git(repo, "tag", "v2.48.2")
    commit(repo, "b")
    commit(repo, "c")
    assert source_version(repo, "1.1.0") == "2.48.2+2"


def test_uncommitted_changes_are_marked(repo):
    git(repo, "tag", "v2.48.2")
    (repo / "f.txt").write_text("edited")
    assert source_version(repo, "1.1.0") == "2.48.2+dirty"
    commit(repo, "b")
    (repo / "f.txt").write_text("edited again")
    assert source_version(repo, "1.1.0") == "2.48.2+1.dirty"


def test_the_nearest_version_tag_wins_and_other_tags_are_ignored(repo):
    git(repo, "tag", "v2.47.0")
    commit(repo, "b")
    git(repo, "tag", "v2.48.0")
    git(repo, "tag", "nightly")
    assert source_version(repo, "1.1.0") == "2.48.0"


def test_without_tags_or_a_checkout_it_falls_back(repo, tmp_path_factory):
    assert source_version(repo, "1.1.0") == "1.1.0"
    assert source_version(tmp_path_factory.mktemp("plain"), "1.1.0") == "1.1.0"


def test_the_updater_compares_only_the_tag_part():
    assert is_newer("2.48.3", "2.48.2+5.dirty")
    assert not is_newer("2.48.2", "2.48.2+5.dirty")
