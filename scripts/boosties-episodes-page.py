#!/usr/bin/env python3
"""Build the 2026 LUP episode dataset and its companion page.

Inputs
  /tmp/opencode/eps.out   query proxy: episode, boosts, sats, people
  /tmp/opencode/lup-feed.xml  LUP RSS, for the one-line "what it was about"

Outputs
  docs/boosties-2026-episodes.json   the dataset (both rankings)
  docs/boosties-2026-companion.html  the standalone page

The summary is the feed's own description, cut at the sponsor block and at a
sentence boundary. No invented editorial.
"""

import html
import json
import re
from pathlib import Path

ROOT = Path("/home/wes/src/lnd-boost-scraper")
EPS = Path("/tmp/opencode/eps.out")
FEED = Path("/tmp/opencode/lup-feed.xml")
FIAT = Path("/tmp/opencode/eps-fiat.out")
OUT_JSON = ROOT / "docs/boosties-2026-episodes.json"
OUT_HTML = ROOT / "docs/boosties-2026-companion.html"

UNIDENTIFIED = {"", "untitled episode", "unknown episode"}


def load_counts():
    rows = json.load(open(EPS)).get("results", [])
    out = []
    for ep, boosts, sats, people in rows:
        ep = (ep or "").strip()
        out.append({
            "episode": ep,
            "number": int(m.group(1)) if (m := re.match(r"(\d+)\s*:", ep)) else None,
            "boosts": int(boosts),
            "sats": int(sats or 0),
            "people": int(people),
            "identified": ep.lower() not in UNIDENTIFIED,
        })
    return out


def load_fiat():
    """Episode -> dollars, from the same window as load_counts()."""
    rows = json.load(open(FIAT)).get("results", []) if FIAT.exists() else []
    out = []
    for ep, cents, boosts, people in rows:
        cents = int(cents or 0)
        if cents <= 0:
            continue
        out.append({
            "episode": (ep or "").strip(),
            "number": int(m.group(1)) if (m := re.match(r"(\d+)\s*:", ep or "")) else None,
            "fiat_cents": cents,
            "usd": cents / 100.0,
            "boosts": int(boosts),
            "people": int(people),
        })
    return sorted(out, key=lambda r: (-r["fiat_cents"], -r["boosts"]))[:12]


def load_feed():
    raw = FEED.read_text(encoding="utf-8", errors="replace")
    items = re.findall(r"<item>(.*?)</item>", raw, re.S)

    def grab(block, tag):
        m = re.search(rf"<{tag}[^>]*>(.*?)</{tag}>", block, re.S)
        return m.group(1) if m else ""

    feed = {}
    for it in items:
        title = html.unescape(grab(it, "title")).strip()
        m = re.match(r"(\d+)\s*:\s*(.+)", title)
        if not m:
            continue
        num = int(m.group(1))
        desc = grab(it, "description")
        desc = re.sub(r"<br\s*/?>", " ", desc, flags=re.I)
        desc = html.unescape(re.sub(r"<[^>]+>", " ", desc))
        desc = re.sub(r"\s+", " ", desc).strip()
        desc = re.split(r"Sponsored By\s*:", desc, flags=re.I)[0].strip()
        feed[num] = {"title": title, "summary": one_sentence(desc)}
    return feed


def one_sentence(text, limit=230):
    """Up to the first sentence that fits, else the first `limit` chars."""
    text = text.strip()
    if not text:
        return ""
    sentences = re.split(r"(?<=[.!?])\s+", text)
    out = ""
    for s in sentences:
        if out and len(out) + len(s) + 1 > limit:
            break
        out = (out + " " + s).strip()
        if len(out) >= 120:
            break
    if len(out) > limit:
        out = out[: limit - 1].rsplit(" ", 1)[0] + "…"
    return out


def build():
    counts = load_counts()
    fiat = load_fiat()
    feed = load_feed()
    for row in counts + fiat:
        info = feed.get(row["number"] or -1, {})
        row["title"] = info.get("title") or (row["episode"] or "(no label)")
        row["summary"] = info.get("summary", "")

    identified = [r for r in counts if r["identified"]]
    by_count = sorted(identified, key=lambda r: (-r["boosts"], -r["people"], -r["sats"]))[:12]
    by_sats = sorted(identified, key=lambda r: (-r["sats"], -r["boosts"]))[:12]
    excluded = [r for r in counts if not r["identified"]]

    dataset = {
        "generated": "2026-12-10",
        "show": "LINUX Unplugged",
        "window": "2026-01-01 through pull",
        "source": "lnd-boost-scraper query proxy + LUP RSS",
        "notes": [
            "boosts = boost action only (no streams)",
            "people = distinct senders on that episode",
            "sats = sum of value_sat_total; fiat boosts carry 0 sats",
            "summaries come from the feed description, cut at the sponsor block",
        ],
        "most_boosted": by_count,
        "most_supported": by_sats,
        "most_fiat": fiat,
        "unidentified_excluded": excluded,
    }
    OUT_JSON.parent.mkdir(parents=True, exist_ok=True)
    OUT_JSON.write_text(json.dumps(dataset, indent=1) + "\n")
    OUT_HTML.write_text(render(dataset))
    print(f"wrote {OUT_JSON}")
    print(f"wrote {OUT_HTML}")


def esc(t):
    return html.escape(str(t))


def rows_table(rows, metric):
    head = ("<tr><th>#</th><th>Episode</th><th>Boosts</th><th>People</th><th>Sats</th><th>What it was about</th></tr>")
    body = []
    for i, r in enumerate(rows, 1):
        body.append(
            f"<tr><td>{i}</td><td><strong>{esc(r['title'])}</strong></td>"
            f"<td class='num'>{r['boosts']:,}</td><td class='num'>{r['people']:,}</td>"
            f"<td class='num'>{r['sats']:,}</td><td>{esc(r['summary'] or '—')}</td></tr>"
        )
    return f"<table>{head}{''.join(body)}</table>"


def fiat_table(rows):
    head = "<tr><th>#</th><th>Episode</th><th>Fiat (USD)</th><th>Boosts</th><th>People</th><th>What it was about</th></tr>"
    body = []
    for i, r in enumerate(rows, 1):
        body.append(
            f"<tr><td>{i}</td><td><strong>{esc(r['title'])}</strong></td>"
            f"<td class='num'>${r['usd']:,.2f}</td><td class='num'>{r['boosts']:,}</td>"
            f"<td class='num'>{r['people']:,}</td><td>{esc(r['summary'] or '—')}</td></tr>"
        )
    return f"<table>{head}{''.join(body)}</table>"


def card(rows, metric, label):
    top = rows[0]
    val = top[metric]
    unit = {"boosts": "boosts", "sats": "sats"}[metric]
    return (f"<div class='card'><strong>{label}: {esc(top['title'])}</strong> "
            f"with {val:,} {unit}.</div>")


def render(ds):
    mc, ms = ds["most_boosted"], ds["most_supported"]
    ex = ds["unidentified_excluded"]
    ex_rows = "".join(
        f"<tr><td>{esc(r['episode'] or '(blank label)')}</td><td class='num'>{r['boosts']:,}</td>"
        f"<td class='num'>{r['people']:,}</td><td class='num'>{r['sats']:,}</td></tr>"
        for r in ex
    )
    return f"""<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Boosties 2026 · LUP episodes</title>
<style>
:root{{--accent:#e2631b;--ink:#111;--muted:#555;--card:#f6f8fb;--line:#dfe5ee;--warn:#fff7e6}}
*{{box-sizing:border-box}}
body{{font-family:system-ui,-apple-system,"Segoe UI",Roboto,sans-serif;max-width:960px;margin:0 auto;padding:24px 20px 64px;line-height:1.6;color:var(--ink);background:#fff}}
h1{{font-size:27px;line-height:1.2;margin:6px 0 8px}}
h2{{font-size:19px;margin-top:34px;border-bottom:2px solid var(--accent);padding-bottom:4px}}
.kicker{{font-size:12px;letter-spacing:.15em;text-transform:uppercase;color:var(--accent);font-weight:700}}
.src{{font-size:12.5px;color:var(--muted)}}
.card{{background:var(--card);border:1px solid var(--line);border-radius:8px;padding:12px 16px;margin:14px 0}}
.warn{{background:var(--warn);border-left:4px solid var(--accent);padding:10px 14px;margin:14px 0}}
table{{border-collapse:collapse;width:100%;font-size:13.5px;margin:12px 0}}
th,td{{text-align:left;padding:6px 8px;border-bottom:1px solid #ddd;vertical-align:top}}
th{{color:var(--accent)}}
td.num{{text-align:right;font-variant-numeric:tabular-nums;white-space:nowrap}}
code{{background:#f0f2f6;padding:1px 5px;border-radius:4px;font-size:12.5px;word-break:break-word}}
ul{{padding-left:1.3em}}li{{margin:5px 0}}
.toc{{font-size:13.5px;margin:10px 0 0}}.toc a{{color:var(--accent);text-decoration:none}}
.small{{font-size:12.5px;color:var(--muted)}}
@media (max-width:600px){{td:nth-child(4),th:nth-child(4){{display:none}}}}
</style>
</head>
<body>
<p class="kicker">LINUX Unplugged · Boosties 2026 · companion</p>
<h1>Which LUP episodes pulled the most support in 2026</h1>
<p class="src">Generated {ds['generated']} from <code>lnd-boost-scraper</code> (query proxy) and the LUP RSS feed. Summaries are the feed's own descriptions. Not final: the year runs through Dec 31.</p>
<p class="toc"><a href="#count">Most boosted</a> · <a href="#sats">Most supported</a> · <a href="#fiat">Most fiat</a> · <a href="#excluded">Excluded labels</a> · <a href="#data">Dataset</a></p>

<div class="card"><strong>One paragraph.</strong> 671: Windows Without Windows leads by number of boosts (49, from 38 different people), while 688: Eyes on Deck leads by sats (1,364,133) from only 16 boosts. The two rankings disagree because a boost's size varies enormously: a few large boosts can outweigh many small ones. Honest framing: 671 is the most widely supported episode, 688 the most supported in sats, and 680: Go Hack Yourself the most supported in fiat ($1,030.00). Sats and fiat are separate rails and are never added together.</div>

<h2 id="count">Most boosted (by number of boosts)</h2>
{card(mc, 'boosts', 'Leader')}
{rows_table(mc, 'boosts')}

<h2 id="sats">Most supported (by sats)</h2>
{card(ms, 'sats', 'Leader')}
<div class="warn"><strong>Fiat is not in this number.</strong> Fiat boosts carry 0 sats, so an episode with a big dollar boost can rank low here. Sats and fiat are separate rails and are never added together.</div>
{rows_table(ms, 'sats')}

<h2 id="fiat">Most supported by fiat (dollars)</h2>
<div class="warn"><strong>A different rail.</strong> Fiat boosts carry 0 sats, so this list is disjoint from the sats one above. Dollars here are face value, never converted at a BTC rate, and are never added to sats.</div>
{fiat_table(ds['most_fiat'])}

<h2 id="excluded">Excluded: labels that identify no episode</h2>
<p>These carry real money but cannot fairly win a "which episode" award, so they are listed, not ranked.</p>
<table><tr><th>Label</th><th>Boosts</th><th>People</th><th>Sats</th></tr>{ex_rows}</table>

<h2 id="data">Dataset</h2>
<p>Both rankings are one JSON file: <code>docs/boosties-2026-episodes.json</code>. Fields per row: <code>episode</code>, <code>number</code>, <code>title</code>, <code>summary</code>, <code>boosts</code>, <code>sats</code>, <code>people</code>, <code>identified</code>.</p>
<ul>
<li>boosts = <code>boost</code> action only; streams are excluded</li>
<li>people = distinct senders on that episode</li>
<li>sats = sum of <code>value_sat_total</code>; fiat boosts contribute 0 sats</li>
</ul>

<p class="small">Outside the live doc. The doc stays the lead sheet; this page is the drawer.</p>
</body>
</html>
"""


if __name__ == "__main__":
    build()
