"""Offline fixtures only: no token, network access, or repository writes."""

import contextlib
import io
import os
import unittest
from unittest.mock import patch

import upstream_monitor as monitor

BASE = monitor.REVIEWED_COMMIT
HEAD = "b" * 40
OFFICIAL_BASE = monitor.REVIEWED_OFFICIAL
OFFICIAL_HEAD = "c" * 40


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


def fixture(head=BASE, files=None, status="identical", official_head=OFFICIAL_BASE,
            official_files=None, official_status=None):
    return FixtureAPI({
        f"/repos/{monitor.FIRMWARE}/commits/{OFFICIAL_BASE}": {"sha": OFFICIAL_BASE},
        f"/repos/{monitor.FIRMWARE}/commits/main": {"sha": official_head},
        f"/repos/{monitor.FIRMWARE}/compare/{OFFICIAL_BASE}...{official_head}?per_page=1": {
            "status": official_status or ("ahead" if official_head != OFFICIAL_BASE else "identical"),
            "base_commit": {"sha": OFFICIAL_BASE}, "merge_base_commit": {"sha": OFFICIAL_BASE},
            "ahead_by": int(official_head != OFFICIAL_BASE), "behind_by": 0,
            "total_commits": int(official_head != OFFICIAL_BASE), "files": official_files or []},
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
        for api, status, text in ((fixture(), 0, "No tracked compatibility"),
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


    def official_comparison(self, api, head=OFFICIAL_HEAD):
        return api.responses[f"/repos/{monitor.FIRMWARE}/compare/{OFFICIAL_BASE}...{head}?per_page=1"]

    def run_main(self, api):
        with patch.dict(os.environ, {"GITHUB_TOKEN": "fixture"}, clear=True), \
                patch.object(monitor, "GitHub", return_value=api), \
                contextlib.redirect_stdout(io.StringIO()) as output:
            code = monitor.main()
        return code, output.getvalue()

    def test_official_relevant_paths_trigger_review(self):
        for name in ("docs/companion_protocol.md", "examples/companion_radio/MyMesh.cpp",
                     "examples/companion_radio/DataStore.h", "examples/companion_radio/NodePrefs.h",
                     "examples/companion_radio/main.cpp", "src/helpers/BaseChatMesh.h",
                     "src/helpers/ArduinoSerialInterface.cpp", "src/helpers/BaseSerialInterface.h",
                     "src/helpers/MultiSerialInterface.h", "src/helpers/esp32/SerialBLEInterface.cpp",
                     "src/helpers/nrf52/SerialBLEInterface.h", "src/helpers/rp2040/SerialBLEInterface.h",
                     "src/helpers/wifi/SerialWifiInterface.h", "src/helpers/ethernet/SerialEthernetInterface.cpp"):
            with self.subTest(name=name):
                api = fixture(official_head=OFFICIAL_HEAD, official_files=[{"filename": name, "status": "modified"}])
                code, body = self.run_main(api)
                self.assertEqual(code, 1)
                self.assertIn("Official compatibility paths changed:", body)
                self.assertIn(f"{OFFICIAL_BASE}...{OFFICIAL_HEAD}", body)
                self.assertNotIn(name, body)
                self.assertNotIn("inspect main drift manually", body)

    def test_official_unrelated_paths_pass_without_claiming_upstreams_match(self):
        for name in ("README.md", "examples/repeater/main.cpp", "src/helpers/ui/DisplayDriver.h",
                     "examples/companion_radio/ui-new/UITask.cpp", "examples/companion_radio/ui-orig/UITask.cpp",
                     "examples/companion_radio/ui-tiny/UITask.h", "examples/companion_radio/AbstractUITask.h"):
            with self.subTest(name=name):
                code, body = self.run_main(fixture(official_head=OFFICIAL_HEAD,
                    official_files=[{"filename": name, "status": "modified"}]))
                self.assertEqual(code, 0)
                self.assertIn("outside the tracked compatibility paths", body)
                self.assertNotIn("Upstreams match", body)

    def test_official_both_rename_directions_trigger(self):
        for old, new in (("docs/companion_protocol.md", "unrelated.md"),
                         ("unrelated.md", "src/helpers/BaseChatMesh.cpp")):
            code, body = self.run_main(fixture(official_head=OFFICIAL_HEAD, official_files=[{
                "filename": new, "previous_filename": old, "status": "renamed"}]))
            self.assertEqual(code, 1)
            self.assertIn("Official compatibility paths changed:", body)

    def test_capped_official_comparison_reports_stable_release_and_requires_review(self):
        files = [{"filename": f"other/{index}.md", "status": "modified"} for index in range(300)]
        for tag in (monitor.KNOWN_COMPANION, "companion-v1.19.0"):
            with self.subTest(tag=tag):
                api = fixture(official_head=OFFICIAL_HEAD, official_files=files)
                api.responses[f"/repos/{monitor.FIRMWARE}/releases?per_page=100&page=1"] = [release(tag)]
                code, body = self.run_main(api)
                self.assertEqual(code, 1)
                self.assertIn("Review required: official compatibility path coverage is incomplete", body)
                self.assertIn("300-file limit", body)
                self.assertIn(f"Latest stable companion: [{tag}]", body)
                self.assertIn(f"Known companion baseline: `{monitor.KNOWN_COMPANION}`", body)
                self.assertNotIn("outside the tracked compatibility paths", body)
                self.assertNotIn("No tracked compatibility or release drift", body)

    def test_capped_official_comparison_reports_validated_compatibility_paths(self):
        files = [{"filename": f"other/{index}.md", "status": "modified"} for index in range(299)]
        files.append({"filename": "docs/companion_protocol.md", "status": "modified"})
        api = fixture(official_head=OFFICIAL_HEAD, official_files=files)
        code, body = self.run_main(api)
        self.assertEqual(code, 1)
        self.assertIn("official compatibility path coverage is incomplete", body)
        self.assertIn("Official compatibility paths changed: companion protocol.", body)

        files[-1]["status"] = "renamed"
        code, body = self.run_main(api)
        self.assertEqual(code, 1)
        self.assertIn("no complete observation", body)
        self.assertNotIn("Latest stable companion", body)

    def test_official_invalid_or_rewritten_comparisons_fail_closed(self):
        cases = [
            {"files": [{"filename": "README.md", "status": "modified"}] * 301},
            {"status": "diverged"}, {"status": "behind"},
            {"merge_base_commit": {"sha": "d" * 40}}, {"ahead_by": 2},
            {"files": None}, {"files": [{}]}, {"files": [{"filename": "README.md"}]},
            {"files": [{"filename": "README.md", "status": "renamed"}]},
            {"files": [{"filename": "README.md", "previous_filename": 4, "status": "renamed"}]},
        ]
        for changes in cases:
            with self.subTest(changes=changes):
                api = fixture(official_head=OFFICIAL_HEAD)
                self.official_comparison(api).update(changes)
                code, body = self.run_main(api)
                self.assertEqual(code, 1)
                self.assertIn("no complete observation", body)
        api = fixture(official_head=OFFICIAL_HEAD)
        del self.official_comparison(api)["files"]
        self.assertEqual(self.run_main(api)[0], 1)

    def test_official_api_error_and_malicious_metadata_are_not_rendered(self):
        attack = "::error:: @owner secret [click](https://attacker.example)"
        api = fixture(official_head=OFFICIAL_HEAD, official_files=[{
            "filename": "docs/companion_protocol.md", "previous_filename": attack,
            "status": "renamed", "patch": attack}])
        self.official_comparison(api)["html_url"] = attack
        code, body = self.run_main(api)
        self.assertEqual(code, 1)
        self.assertNotIn(attack, body)
        api.responses[f"/repos/{monitor.FIRMWARE}/commits/main"] = RuntimeError(attack)
        code, body = self.run_main(api)
        self.assertEqual(code, 1)
        self.assertIn("no complete observation", body)
        self.assertNotIn(attack, body)
        api.responses[f"/repos/{monitor.FIRMWARE}/commits/main"] = {"sha": attack}
        self.assertEqual(self.run_main(api)[0], 1)

    def test_redirects_and_non_api_paths_are_rejected(self):
        with self.assertRaises(RuntimeError):
            monitor.NoRedirect().redirect_request(None, None, 302, "", {}, "https://attacker.example")
        with self.assertRaises(ValueError):
            monitor.GitHub("fixture").request("https://attacker.example")


if __name__ == "__main__":
    unittest.main()
