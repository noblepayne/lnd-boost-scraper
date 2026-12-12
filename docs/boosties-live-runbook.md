# Boosties live runbook

For the agent running the Boosties segment live. Follow it in order; every
number you put in the doc comes from the files this produces, never from
memory or from earlier in the conversation.

Show: LINUX Unplugged · Segment: Boosties 2026 · Runs: the day of the show.

---

## 0. Why this exists

The award show happens before Dec 31, so the year is not over. The **cutoff**
is the seam: everything up to it belongs to Boosties 2026, everything after it
belongs to the next one. The cutoff is written to disk
(`docs/boosties-cutoff.json`), not remembered, so next year resumes with
`--since auto` instead of double-counting or losing the gap.

---

## 1. Run it (one command)

From the repo root:

```bash
scripts/boosties-now.sh
```

That pulls a fresh calculation, freezes the window at *this second*, records the
cutoff, and writes:

| File | What |
|---|---|
| `/tmp/boosties-live.md` | the sheet, ready to read on air |
| `/tmp/boosties-live.json` | the exact payload the sheet was rendered from |
| `/tmp/boosties-live-campaign.json` | the campaign line's source |
| `docs/boosties-cutoff.json` | the recorded cutoff (this is the hand-off) |

Useful variants:

```bash
scripts/boosties-now.sh --since auto     # resume from the last recorded cutoff
BOOSTIES_OUT=/tmp/boosties-recheck scripts/boosties-now.sh --ledger /tmp/scratch.json
                                         # re-check without touching the real cutoff
```

Run it **a few minutes before the segment**, not during it. If a boost lands
mid-segment and Wes wants the newer number, that is a new cutoff and his call:
re-run with `--record` only if he says to move the seam.

---

## 2. Verify before you read anything aloud

- The sheet's first lines show the **Window** with the frozen cutoff time. If it
  says "now" or is missing, stop.
- `docs/boosties-cutoff.json` contains the same `cutoff` epoch the sheet prints.
- Reconcile the campaign line: `fiat + sats = raised`. If the sheet prints
  **MISMATCH**, do not read the campaign numbers; say the figure is being
  re-checked.
- Scan **Identity merges performed**. Each line is one person folded from
  several handles. If any looks wrong (two different people merged), say so to
  Wes *before* air; do not edit the aliases yourself during the show.
- A tie is a feature: `**Tie at N weeks**` is printed for a reason. Announce it
  as a tie, never silently pick one.

---

## 3. Fill the doc

Put this where the show doc has its Boosties section. Fill every `___` from
`/tmp/boosties-live.md`, copying the numbers exactly as printed (do not re-round
or re-derive). Delete a line only if the sheet shows nothing for it.

```markdown
## Boosties 2026

Cutoff: ___ (from /tmp/boosties-live.md header)

+ Top sats: ___ — ___ sats
+ Top count: ___ — ___ boosts
+ Top fiat: ___ — $___
+ Member-free consistency: ___ (___ weeks)___
+ Biggest single sat boost: ___ (___ sats)___
+ Biggest single fiat boost: ___ ($___)
+ Most-boosted episode: ___ (___ boosts)
+ Streams: ___ sats from ___ streamers (___ events)
+ Totals: ___ boosts from ___ people, ___ sats · fiat ___ from ___ people, $___
+ 700 club (subset of the year, not additional): $___ raised, ___ contributions
```

Notes for the `___` after member-free: if the sheet printed a tie, write
`(tie with ___ at N weeks)`. For the biggest sat boost, append `(tie, N at this
amount)` when the sheet says so.

---

## 4. Rules you must not break

1. **Sats and fiat are separate rails.** Never add them. Never convert fiat to
   sats at a BTC rate for the segment.
2. **The campaign is a subset.** "Of which #700club: …", never "plus".
3. **Report both when both exist**: top sats, top count, top fiat, member-free.
   Member-free is presence, not money; it has no amount by design.
("Report both" means the rails, not that every board gets a segment.)
4. **Say the cutoff time** when you present, e.g. "as of 10:04 this morning".
5. **Do not invent definitions.** If the sheet does not have a number (for
   example a cross-rail "biggest boost"), do not compute one on air.
6. Names appear as the sheet prints them (already folded and display-cleaned).
   Do not re-suffix a name with `@fountain.fm`.

---

## 5. Failure modes

| Symptom | Do |
|---|---|
| `no cutoff recorded` | the ledger is empty; run once without `--since auto` |
| API unreachable / no output | the scraper box is down; check `systemctl is-active lnd-boost-scraper` on nodecan before retrying |
| No rate (`rate` missing) | do not read sats as dollars; skip the dollar framing and say the rate is unavailable |
| Campaign MISMATCH | read the leaderboards, say the campaign figure is being rechecked |
| A merge looks wrong | tell Wes; do not edit `resources/boosties-aliases.edn` live |
| Numbers look stale | check the sheet's Window line; rerun `scripts/boosties-now.sh` |

---

## 6. After the show

- Keep `/tmp/boosties-live.*` until the episode ships.
- Commit the recorded cutoff so it survives:
  `git add docs/boosties-cutoff.json && git commit -m "boosties: record 2026 cutoff"`
- Next year: `scripts/boosties-now.sh --since auto`.
