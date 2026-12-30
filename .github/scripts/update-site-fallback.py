#!/usr/bin/env python3
"""Update the static fallback version on teleendless.com to the latest stable release.

Run by .github/workflows/site-fallback.yml when a stable release is published
(or manually via workflow_dispatch). Reads the latest stable release from the
GitHub API (releases/latest skips prereleases, so betas never land here) and
rewrites only the fallback values in index.html, about.html and llms.txt:
version strings, download hrefs, APK size, SHA-256, release date and the
what's-new notes. The live page still refreshes itself from GitHub via
JavaScript; this keeps the no-JS / crawler view correct too.

Idempotent: if the fallback already matches the latest stable release,
nothing is written and the workflow makes no commit.
"""
import json
import os
import re
import sys
import urllib.request
from datetime import datetime, timezone

REPO = os.environ.get("GITHUB_REPOSITORY", "hasibullakhan/TeleEndless")
TOKEN = os.environ.get("GH_TOKEN", "")


def fetch_latest_stable():
    req = urllib.request.Request(
        f"https://api.github.com/repos/{REPO}/releases/latest",
        headers={"Accept": "application/vnd.github+json",
                 **({"Authorization": f"Bearer {TOKEN}"} if TOKEN else {})},
    )
    with urllib.request.urlopen(req, timeout=30) as r:
        rel = json.load(r)
    if rel.get("prerelease") or rel.get("draft"):
        sys.exit("Latest release is a prerelease/draft - not touching the site.")
    tag = rel["tag_name"]                      # e.g. v3.18.3
    version = tag.lstrip("v")                  # e.g. 3.18.3
    if "-" in version:
        sys.exit(f"Version {version} looks like a beta - not touching the site.")
    apk = next((a for a in rel["assets"] if a["name"] == f"TeleEndless-{tag}.apk"), None)
    if apk is None:
        sys.exit(f"No TeleEndless-{tag}.apk asset on the release - aborting.")
    digest = (apk.get("digest") or "").removeprefix("sha256:")
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        sys.exit("Release asset has no sha256 digest - aborting.")
    published = datetime.fromisoformat(rel["published_at"].replace("Z", "+00:00"))
    return {
        "tag": tag,
        "version": version,
        "size_bytes": apk["size"],
        "size_mb": f"{apk['size'] / 1048576:.1f}",
        "sha256": digest,
        "date": published.astimezone(timezone.utc).strftime("%-d %B %Y"),
        "notes_md": rel.get("body") or "",
        "download_url": apk["browser_download_url"],
    }


def notes_html(md):
    """Turn the first part of the release notes into simple fallback HTML.

    Keeps headings/bullets readable; anything fancy is flattened to text.
    The live page replaces this with the full notes via JavaScript anyway.
    """
    lines, out, in_list = md.strip().splitlines(), [], False
    for raw in lines:
        line = raw.strip()
        if not line:
            continue
        line = re.sub(r"\[([^\]]+)\]\([^)]+\)", r"\1", line)      # links -> text
        line = line.replace("**", "").replace("`", "")
        line = (line.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
        if line.startswith(("- ", "* ")):
            if not in_list:
                out.append("<ul>"); in_list = True
            out.append(f"<li>{line[2:]}</li>")
        else:
            if in_list:
                out.append("</ul>"); in_list = False
            text = line.lstrip("# ").strip()
            out.append(f"<h4>{text}</h4>" if not out else f"<p>{text}</p>")
        if len(out) > 14:            # fallback stays short; live page shows all
            break
    if in_list:
        out.append("</ul>")
    return "".join(out) or "<p>See the GitHub release for details.</p>"


def sub_all(text, pattern, repl, label, count_expected=None):
    new, n = re.subn(pattern, repl, text, flags=re.S)
    print(f"  {label}: {n} replacement(s)")
    if count_expected is not None and n != count_expected:
        print(f"  WARNING: expected {count_expected}")
    return new


def update_index(html, rel):
    v, tag = rel["version"], rel["tag"]
    # schema + FAQ + chip + file names + what's-new title + release details:
    # every plain version string that names the current stable release.
    html = sub_all(html, r'"softwareVersion":"[0-9]+\.[0-9]+\.[0-9]+"',
                   f'"softwareVersion":"{v}"', "schema softwareVersion", 1)
    html = sub_all(html, r'"fileSize":"[0-9.]+MB"', f'"fileSize":"{rel["size_mb"]}MB"',
                   "schema fileSize", 1)
    html = sub_all(html, r"The latest stable release is v[0-9]+\.[0-9]+\.[0-9]+\.",
                   f"The latest stable release is {tag}.", "FAQ schema latest", 1)
    html = sub_all(html, r"Latest stable release: <b>v[0-9]+\.[0-9]+\.[0-9]+</b>",
                   f"Latest stable release: <b>{tag}</b>", "FAQ visible latest", 1)
    html = sub_all(html, r"releases/download/v[0-9]+\.[0-9]+\.[0-9]+/TeleEndless-v[0-9]+\.[0-9]+\.[0-9]+\.apk",
                   f"releases/download/{tag}/TeleEndless-{tag}.apk", "download hrefs")
    html = sub_all(html, r'(<b class="js-ver">)v[0-9]+\.[0-9]+\.[0-9]+(</b>)',
                   rf"\g<1>{tag}\g<2>", "version chip", 1)
    html = sub_all(html, r'(<span class="js-ver">)v[0-9]+\.[0-9]+\.[0-9]+(</span>)',
                   rf"\g<1>{tag}\g<2>", "hero card version", 1)
    html = sub_all(html, r'(<dd class="js-ver">)v[0-9]+\.[0-9]+\.[0-9]+(</dd>)',
                   rf"\g<1>{tag}\g<2>", "release details version", 1)
    html = sub_all(html, r'(<b class="js-verp">)[0-9]+\.[0-9]+\.[0-9]+(</b>)',
                   rf"\g<1>{v}\g<2>", "plain version", 1)
    html = sub_all(html, r"TeleEndless-v[0-9]+\.[0-9]+\.[0-9]+\.apk",
                   f"TeleEndless-{tag}.apk", "APK file names")
    html = sub_all(html, r'(<h3 class="js-logtitle">)TeleEndless v[0-9]+\.[0-9]+\.[0-9]+(</h3>)',
                   rf"\g<1>TeleEndless {tag}\g<2>", "what's-new title", 1)
    html = sub_all(html, r'(<div class="log js-log">).*?(</div>\s*<p class="note bnonly")',
                   lambda m: m.group(1) + notes_html(rel["notes_md"]) + m.group(2),
                   "what's-new notes", 1)
    html = sub_all(html, r'(class="js-size">)[0-9.]+ MB(<)',
                   rf"\g<1>{rel['size_mb']} MB\g<2>", "APK size MB")
    html = sub_all(html, r'(<span class="js-bytes">)[0-9,]+ bytes(</span>)',
                   rf"\g<1>{rel['size_bytes']:,} bytes\g<2>", "APK size bytes", 1)
    html = sub_all(html, r'(<span class="js-sha">)[0-9a-f]{64}(</span>)',
                   rf"\g<1>{rel['sha256']}\g<2>", "SHA-256", 1)
    html = sub_all(html, r'(<b class="js-date">)[^<]+(</b>)',
                   rf"\g<1>{rel['date']}\g<2>", "release date", 1)
    return html


def update_about(html, rel):
    html = sub_all(html, r'"softwareVersion":"[0-9]+\.[0-9]+\.[0-9]+"',
                   f'"softwareVersion":"{rel["version"]}"', "about schema version", 1)
    html = sub_all(html, r'"fileSize":"[0-9.]+MB"', f'"fileSize":"{rel["size_mb"]}MB"',
                   "about schema fileSize")
    return html


def update_llms(text, rel):
    return sub_all(text, r"Latest stable release: v[0-9]+\.[0-9]+\.[0-9]+",
                   f"Latest stable release: {rel['tag']}", "llms latest", 1)


def main():
    rel = fetch_latest_stable()
    print(f"Latest stable: {rel['tag']}  {rel['size_bytes']:,} bytes  {rel['date']}")
    changed = []
    for path, fn in [("index.html", update_index),
                     ("about.html", update_about),
                     ("llms.txt", update_llms)]:
        print(path)
        with open(path, encoding="utf-8") as f:
            old = f.read()
        new = fn(old, rel)
        if new != old:
            with open(path, "w", encoding="utf-8") as f:
                f.write(new)
            changed.append(path)
    print("Changed:", ", ".join(changed) if changed else "nothing (already up to date)")


if __name__ == "__main__":
    main()
