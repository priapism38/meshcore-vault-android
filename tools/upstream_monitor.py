"""Read-only upstream metadata monitor; never downloads or runs upstream code.

Exit 1 means drift or an incomplete observation; the Actions summary distinguishes
these. Baselines are reviewed observations, not claims that integration is done.
Advance them only after owner review. No issues, comments or commits are written.
"""

import json
import os
import re
import sys
import urllib.error
import urllib.request

APP = "thatSFguy/meshcore-mobile-app"
FIRMWARE = "meshcore-dev/MeshCore"
REVIEWED_COMMIT = "a7e6c66a3926a66ed8e3999d73f26ca3381141d0"
REVIEWED_ANDROID = "android-v0.11.7"
KNOWN_COMPANION = "companion-v1.18.0"
MAX_PAGES = 100
SHA = re.compile(r"[0-9a-f]{40}")


class NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, req, fp, code, msg, headers, newurl):
        raise RuntimeError("GitHub API redirect refused")


class GitHub:
    def __init__(self, token):
        self.token = token
        self.opener = urllib.request.build_opener(NoRedirect)

    def request(self, path):
        # Only locally constructed API paths; never follow upstream URLs or Link.
        if not path.startswith("/repos/") or "://" in path:
            raise ValueError("Invalid API path")
        request = urllib.request.Request(
            "https://api.github.com" + path,
            headers={
                "Authorization": "Bearer " + self.token,
                "Accept": "application/vnd.github+json",
                "X-GitHub-Api-Version": "2022-11-28",
                "User-Agent": "meshcore-upstream-monitor",
            },
        )
        try:
            with self.opener.open(request, timeout=30) as response:
                return json.load(response)
        except urllib.error.HTTPError as error:
            raise RuntimeError(f"GitHub API returned HTTP {error.code}") from None
        except urllib.error.URLError:
            raise RuntimeError("GitHub API network failure") from None

    def pages(self, path):
        for page in range(1, MAX_PAGES + 1):
            rows = self.request(f"{path}?per_page=100&page={page}")
            if not isinstance(rows, list):
                raise ValueError("Expected API list")
            yield from rows
            if len(rows) < 100:
                return
        raise RuntimeError("API pagination limit reached; observation incomplete")


def checked_sha(value):
    if not isinstance(value, str) or not SHA.fullmatch(value):
        raise ValueError("Invalid upstream commit SHA")
    return value


def stable_release(api, repo, prefix):
    pattern = re.compile(re.escape(prefix) + r"[0-9]+\.[0-9]+\.[0-9]+")
    releases = [
        release for release in api.pages(f"/repos/{repo}/releases")
        if release.get("draft") is False and release.get("prerelease") is False
        and pattern.fullmatch(release.get("tag_name", ""))
    ]
    if not releases:
        raise RuntimeError("No stable release found for configured upstream")
    # The repositories mix tag families. Select stable publication order ourselves.
    return max(releases, key=lambda item: item["published_at"])["tag_name"]


def observe(api):
    base = checked_sha(api.request(f"/repos/{APP}/commits/{REVIEWED_COMMIT}")["sha"])
    if base != REVIEWED_COMMIT:
        raise ValueError("Reviewed commit resolution mismatch")
    head = checked_sha(api.request(f"/repos/{APP}/commits/main")["sha"])
    comparison = api.request(f"/repos/{APP}/compare/{base}...{head}?per_page=1")
    status = comparison["status"]
    if status not in ("ahead", "identical", "behind", "diverged"):
        raise ValueError("Unexpected compare status")
    files = comparison["files"]
    names = [name for file in files for name in
             (file.get("filename", ""), file.get("previous_filename", ""))]
    relevant = any(name.startswith(("androidApp/", "shared/", "gradle/")) or name in
                   ("build.gradle.kts", "settings.gradle.kts", "gradle.properties", "gradlew", "gradlew.bat")
                   for name in names)
    return {"head": head, "status": status, "commits": int(comparison["total_commits"]),
            "relevant": relevant, "files_capped": len(files) >= 300,
            "android": stable_release(api, APP, "android-v"),
            "companion": stable_release(api, FIRMWARE, "companion-v")}


def drift(observation):
    return (observation["head"] != REVIEWED_COMMIT
            or observation["android"] != REVIEWED_ANDROID
            or observation["companion"] != KNOWN_COMPANION)


def report(observation):
    # Only validated SHAs and strict version tags enter Markdown. Never include
    # upstream titles, bodies, authors, filenames or API-supplied URLs.
    head = observation["head"]
    pending = drift(observation)
    lines = ["## Upstream drift monitor", "",
             "**Review required: upstream drift detected.**" if pending else
             "Upstreams match the reviewed tracking baselines.", "",
             f"Reviewed Android baseline: `{REVIEWED_COMMIT}` / `{REVIEWED_ANDROID}`.",
             f"Known companion baseline: `{KNOWN_COMPANION}`.", "",
             f"App main: [{head[:12]}](https://github.com/{APP}/commit/{head})",
             f"[Compare reviewed baseline to main](https://github.com/{APP}/compare/{REVIEWED_COMMIT}...{head})",
             f"Commits ahead of the reviewed baseline: {observation['commits']}."]
    if observation["status"] in ("behind", "diverged"):
        lines.append("History moved behind or diverged from the reviewed baseline; inspect manually.")
    if observation["relevant"]:
        lines.append("Android/shared/build changes are present on main; compare with the stable Android release for unreleased work.")
    elif pending:
        lines.append("No Android/shared/build paths were identified in the returned comparison; inspect main drift manually.")
    if observation["files_capped"]:
        lines.append("GitHub returned its 300-file comparison limit; path coverage is incomplete. Inspect manually.")
    for key, label, repo in (("android", "Latest stable Android", APP),
                             ("companion", "Latest stable companion", FIRMWARE)):
        tag = observation[key]
        lines.append(f"{label}: [{tag}](https://github.com/{repo}/releases/tag/{tag})")
    lines += ["", "Companion monitoring covers app compatibility only; firmware feature work is excluded.",
              "No integration or release approval is implied. This check makes no upstream or repository writes.",
              "A failing run reports pending review on each check until the owner advances the reviewed baselines.",
              "Failure notifications follow each subscriber's GitHub Actions notification preferences."]
    return "\n".join(lines) + "\n"


def emit_summary(text):
    path = os.environ.get("GITHUB_STEP_SUMMARY")
    if path:
        with open(path, "a", encoding="utf-8") as summary:
            summary.write(text)
    print(text)


def main():
    try:
        token = os.environ.get("GITHUB_TOKEN", "")
        if not token:
            raise RuntimeError("GITHUB_TOKEN is required")
        observation = observe(GitHub(token))
        emit_summary(report(observation))
        return int(drift(observation))
    except Exception:
        # Fixed text prevents logging malicious API values or token-bearing errors.
        emit_summary("## Upstream monitor incomplete\n\n"
                     "**Check failed: no complete observation is available.** "
                     "Check API availability, pagination, upstream history and read permissions. "
                     "Reviewed baselines remain unchanged.\n")
        return 1


if __name__ == "__main__":
    sys.exit(main())
