"""Offline fixtures only: no token, network access, or repository writes."""

import contextlib
import io
import os
import unittest
from unittest.mock import patch

import upstream_monitor as monitor

BASE = monitor.REVIEWED_COMMIT
HEAD = "b" * 40


def release(tag, published="2026-11-30T00:00:00Z", **extra):
    return {"tag_name": tag, "published_at": published,
            "draft": False, "prerelease": False, **extra}


class FixtureAPI(monitor.GitHub):
    def __init__(self, responses):
        self.responses = responses
        self.calls = []

    def request(self, path):
        self.calls.append(path)
        value = self.responses[path]
        if isinstance(value, Exception):
            raise value
        return value


def fixture(head=BASE, files=None, status="identical"):
    return FixtureAPI({
        f"/repos/{monitor.APP}/commits/{monitor.REVIEWED_COMMIT}": {"sha": BASE},
        f"/repos/{monitor.APP}/commits/main": {"sha": head},
        f"/repos/{monitor.APP}/compare/{BASE}...{head}?per_page=1": {
            "status": status, "total_commits": int(head != BASE), "files": files or []},
        f"/repos/{monitor.APP}/releases?per_page=100&page=1": [release(monitor.REVIEWED_ANDROID)],
        f"/repos/{monitor.FIRMWARE}/releases?per_page=100&page=1": [release(monitor.KNOWN_COMPANION)],
    })


class MonitorTests(unittest.TestCase):
    def test_reviewed_baselines_are_not_claimed_integrated(self):
        observation = monitor.observe(fixture())
        self.assertFalse(monitor.drift(observation))
        self.assertIn("No integration or release approval is implied", monitor.report(observation))

    def test_unreleased_android_shared_and_renamed_paths_trigger_review(self):
        for name in ("androidApp/new.kt", "shared/new.kt", "gradle.properties"):
            with self.subTest(name=name):
                api = fixture(HEAD, [{"filename": "old.txt", "previous_filename": name}], "ahead")
                observation = monitor.observe(api)
                self.assertTrue(monitor.drift(observation))
                self.assertTrue(observation["relevant"])
                self.assertIn("unreleased work", monitor.report(observation))

    def test_other_main_changes_still_get_manual_review(self):
        observation = monitor.observe(fixture(HEAD, [{"filename": "iosApp/a.swift"}], "ahead"))
        self.assertTrue(monitor.drift(observation))
        self.assertIn("inspect main drift manually", monitor.report(observation))

    def test_capped_compare_and_history_rewrite_are_explicit(self):
        observation = monitor.observe(fixture(HEAD, [{"filename": "a"}] * 300, "diverged"))
        body = monitor.report(observation)
        self.assertIn("path coverage is incomplete", body)
        self.assertIn("diverged", body)
        self.assertTrue(monitor.drift(observation))

    def test_release_pagination_filters_families_and_prereleases(self):
        path = f"/repos/{monitor.APP}/releases"
        api = FixtureAPI({
            path + "?per_page=100&page=1": [release("ios-v99.0.0")] * 100,
            path + "?per_page=100&page=2": [
                release("android-v0.11.7", "2026-01-01T00:00:00Z"),
                release("android-v0.12.0", "2026-02-01T00:00:00Z"),
                release("android-v99.0.0", prerelease=True),
                release("android-v98.0.0", draft=True),
                release("android-v1.0.0\n@owner ::error::injected"),
            ],
        })
        self.assertEqual(monitor.stable_release(api, monitor.APP, "android-v"), "android-v0.12.0")
        self.assertEqual(len(api.calls), 2)

    def test_stable_release_only_changes_trigger_review(self):
        for family, tag in (("android", "android-v0.12.0"), ("companion", "companion-v1.19.0")):
            observation = monitor.observe(fixture())
            observation[family] = tag
            self.assertTrue(monitor.drift(observation))
            self.assertIn(tag, monitor.report(observation))

    def test_missing_stable_and_pagination_limit_fail(self):
        with self.assertRaises(RuntimeError):
            monitor.stable_release(FixtureAPI({"/repos/a/b/releases?per_page=100&page=1": []}), "a/b", "android-v")
        with patch.object(monitor, "MAX_PAGES", 1):
            with self.assertRaises(RuntimeError):
                list(FixtureAPI({"/repos/a/b/releases?per_page=100&page=1": [{}] * 100}).pages("/repos/a/b/releases"))

    def test_main_exit_status_and_summary_distinguish_drift_from_api_error(self):
        for api, status, text in ((fixture(), 0, "match the reviewed"),
                                  (fixture(HEAD, status="ahead"), 1, "drift detected")):
            with patch.dict(os.environ, {"GITHUB_TOKEN": "fixture"}, clear=True), \
                    patch.object(monitor, "GitHub", return_value=api), \
                    contextlib.redirect_stdout(io.StringIO()) as output:
                self.assertEqual(monitor.main(), status)
            self.assertIn(text, output.getvalue())
        with patch.dict(os.environ, {"GITHUB_TOKEN": "fixture"}, clear=True), \
                patch.object(monitor, "observe", side_effect=RuntimeError("secret @owner ::error::")), \
                contextlib.redirect_stdout(io.StringIO()) as output:
            self.assertEqual(monitor.main(), 1)
        self.assertIn("no complete observation", output.getvalue())
        self.assertNotIn("secret", output.getvalue())

    def test_reviewed_commit_requires_exact_sha(self):
        api = fixture()
        api.responses[f"/repos/{monitor.APP}/commits/{monitor.REVIEWED_COMMIT}"]["sha"] = BASE[:7] + "f" * 33
        with self.assertRaises(ValueError):
            monitor.observe(api)
        observation = monitor.observe(fixture())
        observation["head"] = BASE[:7] + "f" * 33
        self.assertTrue(monitor.drift(observation))

    def test_upstream_invalid_sha_is_rejected(self):
        with self.assertRaises(ValueError):
            monitor.observe(fixture("::error::injected"))

    def test_upstream_text_never_enters_output(self):
        api = fixture(HEAD, [{"filename": "::error:: @owner malicious"}], "ahead")
        api.responses[f"/repos/{monitor.APP}/commits/main"]["message"] = "::error:: @owner malicious"
        self.assertNotIn("malicious", monitor.report(monitor.observe(api)))

    def test_redirects_and_non_api_paths_are_rejected(self):
        with self.assertRaises(RuntimeError):
            monitor.NoRedirect().redirect_request(None, None, 302, "", {}, "https://attacker.example")
        with self.assertRaises(ValueError):
            monitor.GitHub("fixture").request("https://attacker.example")


if __name__ == "__main__":
    unittest.main()
