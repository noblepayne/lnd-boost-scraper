#!/usr/bin/env python3
"""Render the Boosties lead sheet from one frozen API payload.

Numbers drift while a show is on air, so the sheet is built from a single saved
response with an explicit cutoff. Everything printed comes from that file; the
markdown and the JSON are kept together so a challenged number can be traced.

Usage:
  python3 scripts/boosties-sheet.py --show lup
  python3 scripts/boosties-sheet.py --show lup --until 1797000000 --out /tmp/boosties
  python3 scripts/boosties-sheet.py --show lup --campaign lup-700-brent

Writes <out>.md and <out>.json. Prints the sheet to stdout as well.
"""

import argparse
import datetime as dt
import hashlib
import json
import os
import sys
import urllib.request
from zoneinfo import ZoneInfo

BASE = "http://100.120.212.39:3223"


def fetch(path, timeout=180):
    with urllib.request.urlopen(f"{BASE}{path}", timeout=timeout) as r:
        return json.load(r)


def fmt(n):
    return f"{int(n or 0):,}"


def usd(cents):
    return f"${(cents or 0) / 100:,.2f}"


SHOW_TZ = ZoneInfo("America/Los_Angeles")


def ts(epoch):
    return dt.datetime.fromtimestamp(epoch, SHOW_TZ).strftime("%Y-%m-%d %H:%M %Z")


def plural(n, word):
    return f"{fmt(n)} {word}" + ("" if int(n or 0) == 1 else "s")


def row(r, key, each=lambda v: fmt(v)):
    return f"+ {r['handle']}: {each(r[key])}  ({plural(r['count'], 'boost')})"


def sheet(payload, campaign=None, aliases_revision=None, args_until=None, resumed=False):
    out = []
    w = out.append

    w("# Boosties")
    w("")
    show = payload.get("show-regex", ".*")
    w(f"+ Show: `{show}`")
    w(f"+ Window: {ts(payload['since'])} → **{ts(payload['until'])}** (frozen"
      + (", resumed from the last cutoff" if resumed else "") + ")")
    w(f"+ Sats and fiat are separate rails and are never added together.")
    if aliases_revision:
        w(f"+ Identity aliases: `{aliases_revision}`")
    w("")

    # --- sat leaderboard -------------------------------------------------
    w("## Top by sats")
    if payload["by-sats"]:
        for r in payload["by-sats"]:
            w(row(r, "sats"))
    else:
        w("+ (none)")
    w("")

    w("## Top by number of boosts")
    for r in payload["by-count"]:
        w(f"+ {r['handle']}: {plural(r['count'], 'boost')}  ({fmt(r['sats'])} sats)")
    w("")

    # --- fiat ------------------------------------------------------------
    w("## Top by fiat (dollars, never converted to sats)")
    for r in payload["fiat"]["by-amount"]:
        w(f"+ {r['handle']}: {usd(r['fiat-cents'])}  ({plural(r['count'], 'boost')})")
    if not payload["fiat"]["by-amount"]:
        w("+ (none)")
    w("")

    # --- members ---------------------------------------------------------
    w("## Member-free: consistency (ISO weeks)")
    for r in payload["by-weeks"]:
        w(f"+ {r['handle']}: {fmt(r['weeks'])} weeks  ({plural(r['count'], 'free boost')})")
    if not payload["by-weeks"]:
        w("+ (none)")
    ties = [r for r in payload["by-weeks"]]
    if len(ties) > 1 and ties[0]["weeks"] == ties[1]["weeks"]:
        w(f"+ **Tie at {ties[0]['weeks']} weeks** — call it on air")
    w("")

    # --- streams ---------------------------------------------------------
    w("## Streams (ambient, sats)")
    for r in payload["streams"]["by-sats"]:
        w(f"+ {r['handle']}: {fmt(r['sats'])} sats  ({plural(r['count'], 'stream')})")
    w("")

    # --- biggest ---------------------------------------------------------
    w("## Biggest single boost (per rail — not comparable)")
    b = payload.get("biggest", {})
    s = b.get("sats")
    if s:
        w(f"+ Sats: {s['handle']}, {fmt(s['sats'])} sats"
          + (f" — tie, {s['ties']} at this amount" if s.get("ties", 1) > 1 else ""))
        if s.get("episode"):
            w(f"  + on {s['episode']}")
    f = b.get("fiat")
    if f:
        w(f"+ Fiat: {f['handle']}, {usd(f['fiat-cents'])}"
          + (f" — tie, {f['ties']} at this amount" if f.get("ties", 1) > 1 else ""))
        if f.get("episode"):
            w(f"  + on {f['episode']}")
    w("")

    # --- episodes --------------------------------------------------------
    w("## Most-boosted episodes (by count; untitled excluded)")
    for e in payload.get("episodes", [])[:5]:
        w(f"+ {e['episode']}: {plural(e['count'], 'boost')}  ({fmt(e['sats'])} sats)")
    w("")

    # --- totals ----------------------------------------------------------
    t = payload["totals"]
    w("## Totals for the window above")
    w(f"+ Boosts: {fmt(t['boosts']['events'])} from {fmt(t['boosts']['people'])} people, "
      f"{fmt(t['boosts']['sats'])} sats")
    w(f"+ Fiat: {fmt(t['fiat']['events'])} from {fmt(t['fiat']['people'])} people, "
      f"{usd(t['fiat']['fiat-cents'])}")
    w(f"+ Member-free: {fmt(t['members']['events'])} from {fmt(t['members']['people'])} people "
      f"(no amount by design)")
    w(f"+ Streams: {fmt(t['streams']['events'])} events from {fmt(t['streams']['people'])} streamers, "
      f"{fmt(t['streams']['sats'])} sats")
    w(f"+ Anonymous bucket (money counts, never ranked): {fmt(payload['anonymous']['events'])} events, "
      f"{fmt(payload['anonymous']['sats'])} sats, {usd(payload['anonymous']['fiat-cents'])}")
    w("")

    # --- campaign --------------------------------------------------------
    if campaign:
        w("## Campaign (subset of the year, not additional money)")
        live = "read live at pull" if args_until else "same cutoff"
        w(f"+ Campaign figure: {live}, generated {ts(campaign['generated_at'])}")
        w(f"+ Meter at pull: {usd(campaign['raised']['usd'] * 100)} raised of "
          f"{usd(campaign['goal']['usd'] * 100)}, {fmt(campaign['raised']['contributions'])} contributions")
        w(f"+ Split: fiat {usd(campaign['split']['fiat']['usd'] * 100)}, "
          f"sats {fmt(campaign['split']['sats']['sats'])} = "
          f"{usd(campaign['split']['sats']['usd'] * 100)}")
        if abs(campaign["split"]["sats"]["usd"] + campaign["split"]["fiat"]["usd"]
               - campaign["raised"]["usd"]) > 0.005:
            w("+ **MISMATCH: split does not reconcile — do not read these numbers**")
        w("")

    # --- merges ----------------------------------------------------------
    merges = payload.get("merges", [])
    if merges:
        w("## Identity merges performed (veto any that look wrong)")
        for m in merges:
            variants = ", ".join(f"`{h}`×{n}" for h, n in m["variants"])
            w(f"+ {m['handle']} ← {variants}")
        w("")

    return "\n".join(out) + "\n"


def read_ledger(path):
    try:
        with open(path) as fh:
            return json.load(fh)
    except (OSError, ValueError):
        return {}


def record_cutoff(path, payload, show):
    """Persist this run's cutoff so the next Boosties starts where this one ended.

    The award show happens weeks before Dec 31, so the next period cannot start
    on Jan 1 without double-counting or losing the gap. The cutoff is the seam,
    and it is written to disk, not remembered.
    """
    ledger = read_ledger(path)
    entry = {
        "cutoff": payload["until"],
        "cutoff_local": ts(payload["until"]),
        "since": payload["since"],
        "show": show,
        "identity_revision": payload.get("identity-revision"),
        "recorded": ts(int(__import__("time").time())),
    }
    history = [h for h in ledger.get("history", []) if h.get("cutoff") != entry["cutoff"]]
    ledger.update(entry)
    ledger["history"] = (history + [entry])[-20:]
    with open(path, "w") as fh:
        json.dump(ledger, fh, indent=1, sort_keys=True)
    return entry


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--show", default="lup")
    ap.add_argument("--until", type=int, default=None, help="freeze the window at this epoch")
    ap.add_argument("--campaign", default=None, help="campaign slug to report as a subset")
    ap.add_argument("--since", default=None,
                    help="window start: an epoch, or 'auto' to resume from the recorded cutoff")
    ap.add_argument("--record", action="store_true",
                    help="record this run's cutoff for the next Boosties")
    ap.add_argument("--ledger",
                    default=os.path.join(os.path.dirname(os.path.abspath(__file__)),
                                         "..", "docs", "boosties-cutoff.json"),
                    help="where the cutoff is recorded")
    ap.add_argument("--out", default="/tmp/boosties")
    args = ap.parse_args()

    since = args.since
    resumed = False
    if since == "auto":
        recorded = read_ledger(args.ledger).get("cutoff")
        if not recorded:
            sys.exit(f"no cutoff recorded in {args.ledger}; run once with --record")
        since = recorded
        resumed = True
    elif since is not None:
        since = int(since)

    q = f"/api/v1/boosties?show={args.show}&limit=10"
    if since:
        q += f"&since={int(since)}"
    if args.until:
        q += f"&until={args.until}"
    payload = fetch(q)

    campaign = None
    if args.campaign:
        campaign = fetch(f"/api/v1/campaigns/{args.campaign}")

    # The server publishes the digest of the rules it actually used. Hashing the
    # local checkout would name revision X while production merged with Y.
    revision = payload.get("identity-revision")

    md = sheet(payload, campaign, revision, args.until, resumed)

    if args.record:
        entry = record_cutoff(args.ledger, payload, args.show)
        md += (f"\n## Cutoff recorded\n+ {entry['cutoff_local']} (epoch {entry['cutoff']})"
               f"\n+ written to `{args.ledger}`; the next Boosties resumes here"
               f" with `--since auto`.\n")
        payload["recorded-cutoff"] = entry

    with open(f"{args.out}.json", "w") as fh:
        json.dump(payload, fh, indent=1, sort_keys=True)
    if campaign is not None:
        # Without this the campaign line cannot be reproduced or audited later.
        with open(f"{args.out}-campaign.json", "w") as fh:
            json.dump(campaign, fh, indent=1, sort_keys=True)
    with open(f"{args.out}.md", "w") as fh:
        fh.write(md)

    sys.stdout.write(md)
    sys.stderr.write(f"\nwrote {args.out}.md and {args.out}.json\n")


if __name__ == "__main__":
    main()
