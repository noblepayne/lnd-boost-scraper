# Boosties — identity, categories, and the year view (v2)

Status: **design proposal, revised after independent review. Not implemented.**

v1 was reviewed and came back **sound-with-changes**, with three blockers. This
version incorporates them. The review is at the bottom so the reasoning survives.

---

## 1. The problem, measured

Leaderboard rows are keyed on `:boostagram/sender_name_normalized`, which is
normalised at ingest (`db/normalize-name`: trim, lowercase, strip a leading `@`)
but is otherwise whatever the app sent. The same person appears multiple times:

| Person | Handles seen | Split |
|---|---|---|
| greg | `greg the lawyer` (22), `gregthelawyer@fountain.fm` (7) | 806,734 + 355,980 sats |
| thedudeabides | `thedudeabides` (8), `thedudeabides@fountain.fm` (11) | 795,000 + 335,653 |
| magnolia | `magnolia mayhem`, `magnolia_mayhem`, `magnolia_mayhem@fountain.fm` | 3 rows |
| + 26 others | app suffix and/or separator variants | — |

329 raw handles, 26-29 of them variants of another. Merging moves the podium:
greg goes from reported 4th (806k sats) to 3rd (1.16M).

**Measured domain fact:** across 2026 boosts on all shows, exactly one app domain
appears — `fountain.fm` (96,219 boosts), plus a single junk `civilytics`. This is
why the rule below is a whitelist, not "any `@domain`".

---

## 2. Identity model (v2)

A handle *often* looks like `local_part@app_namespace`. That grammar is an
observed pattern, **not a data contract** — nothing enforces it.

### 2.1 Auto-merge: whitelisted app namespace only

```
key(h) = lowercase(trim(strip_known_app_domain(h)))
```

`strip_known_app_domain` removes only domains in an explicit list
(`fountain.fm` today). Not "anything after an `@`": `alice@gmail.com` and
`alice@proton.me` are not the same person, and no code establishes that a domain
is an app namespace.

This alone merges 26 of the 29 observed cases.

### 2.2 Curated aliases (config)

Separator variants are **not** merged by rule. `chris-2` / `chris 2`,
`bob smith` / `bobsmith` can be different people, and a purely syntactic rule
cannot establish personhood. They go in an explicit alias map, reviewed once:

```clojure
{:aliases {"magnolia_mayhem" "magnolia_mayhem"
           "magnolia_mayhem@fountain.fm" "magnolia_mayhem"
           "magnolia mayhem" "magnolia_mayhem"
           "gregthelawyer@fountain.fm" "greg the lawyer"}
 :split   #{"..."}}                  ; veto a rule merge
```

### 2.3 Class guard — never merge across buckets

`handle-class` returns `:named`, `:anonymous` (`anonymous`), or `:auto` (`n/a`,
`user####`). Canonicalisation must **never** merge a named handle into the
anonymous or auto bucket, or vice versa: `anonymous!` is currently `:named` while
`anonymous` is the bucket; `N/A` is `:auto` while `na` is `:named`. Merging those
would either rank a non-person or hide a real booster.

Rule: normalise → classify → group. A key whose members span classes is a
conflict, logged and left unmerged.

### 2.4 Self-exclusion must use the canonical key

Today `contributions` compares the **raw** handle to `self-boosters`, so a
hypothetical `noblepayne@fountain.fm` survives and would then fold to
`noblepayne` — a self-boost counted despite `exclude-self?`. Exclusion must run
on the canonical key, after normalisation.

### 2.5 Reject empty keys

Non-ASCII and emoji-only handles can canonicalise to an empty string. An empty
key must never form a person; it folds to the anonymous/other bucket.

### 2.6 Display names

Defaults to the most-used variant **without** an app domain; ties broken
alphabetically; overridable per key. (`greg` in the example above requires an
override, since the default would pick `greg the lawyer`.)

---

## 3. Data flow (v2) — one semantics, not one query shape

v1 claimed "one row per raw handle" as a universal intermediate. That is wrong:
a raw rollup cannot reproduce payment-identity dedupe, cannot union weeks, and
does not retain episode/app/message/identity for the derived boards.

**The invariant is one accounting and identity semantics per stream, not one
physical query.**

| Stream | Source | Why |
|---|---|---|
| Boosts (~966/yr) | `contributions/contributions` — deduped, event-level, in Clojure | dedupe, weeks union, and the extra boards all need events. 966 rows is cheap. |
| Streams (~39k/yr) | `aggregate-by-handle` — server-side rollup | 39k events must not cross the wire. Only count and sats are needed, which are additive. |

Both then fold through the same `key()`. Duplicate payments can no longer become
duplicate counts, and two variants used in the same week union correctly
because folding happens per event for boosts.

Rejected: canonicalising inside a Datalog group-by (not established as
impossible — the repo documents callable query functions — but the aggregate
would still lack dedupe and week union, so it is rejected on semantics).

Computed, not stored: no `sender_key` at ingest, no backfill over ~400k entities,
and a rule change applies retroactively — the same property campaign membership
has. Reproducibility comes from saving the generated artifact plus the alias
revision, not from persisting a key.

---

## 4. Categories (v2)

Two axes are useful **internally** because they stop money being conflated with
presence. They are too formal as an on-air framework, so the segment gets a small
set of clearly labelled headlines rather than an explanation of the model.

**Value:** `sats`, `fiat`, `none` (member-free). Sats and fiat never summed.

**Participation:** once, often (count), consistently (weeks), presence (member).

Boards, each with a definition that can be read out:

| Board | Definition |
|---|---|
| Top sats | sum of `value_sat_total` over sat-denominated boosts |
| Top fiat | sum of `amount_fiat_cents / 100`, no rate conversion, no sats |
| Top count | **all boost types** (this is a change: today `:by-count` is sat-only) |
| Top weeks | distinct ISO weeks in the show's timezone (today: fixed epoch/7 buckets) |
| Member-free | count of member-free boosts; its own board **and** a totals line |
| Newcomers | first-ever boost in the stored history falls in this year |

Optional colour, only if the definitions are agreed before air: biggest single
boost (**per rail** — a cross-rail ranking needs a conversion policy nobody has
chosen), most-boosted episode (**state count vs value, boost vs stream**).

Member-free deserves visible billing: **198 events from 97 people** — more people
than the fiat cohort (61), and the only measure that is not money.

---

## 5. App dimension (v2) — report only, with a taxonomy

Do **not** publish the v1 "app mix" table. Zaprite and Memberful are hardcoded
ingest labels (`upstream/zaprite.clj`, `upstream/r2.clj`), not podcast players;
mixing them with Fountain presents two taxonomies as one, and "Zaprite has 24.7%
of boosts" sounds like player adoption.

`app_name` is stored raw with no normalisation. The report needs five buckets:

| Bucket | Contents |
|---|---|
| Player | client-reported app (Fountain, Podverse, Castamatic, …) |
| Rail | Zaprite, Memberful (Free) — our own ingest labels |
| Manual / junk | `lncli`, `boostbridge`, `boostagram`, `opencode` |
| Missing | no `app_name` (391 rows) |
| Other | long tail below a floor |

Rules: case/whitespace fold; percentages state the denominator; junk and missing
are shown, not dropped. **No per-app averages on air** — they read as quality
judgements about apps.

LUP 2026 YTD, for shape (boosts only; 966 total):

```
Fountain        351 (36.3%)   5.70M sats
Zaprite [rail]  239 (24.7%)   6.29M sats + all fiat
Memberful [rail]198 (20.5%)   0  (free)
Castamatic       92 ( 9.5%)   0.42M sats
Podcast Index    52 ( 5.4%)   1.02M sats
Podverse         25 ( 2.6%)   1.99M sats   (12.9% of boost sats)
```

"36.3%" is of **boost events**, not of audience members.

**Do not apply the identity fold to `app_name`.** App is event metadata; one
person uses several apps. Folding it through person identity would erase that or
arbitrarily attribute all of someone's support to one app.

---

## 6. Campaign relationship (v2) — read the meter, do not re-derive it

v1 proposed annotating boost rows with `campaigns/matches-boost?`. That is **a
different rule from the meter's**:

- the meter goes through `counted-contributions` → `member?`, which also applies
  the campaign window, show scope, payment-identity aliases and `included-ids`;
- `matches-boost?` checks only message and episode on one raw boost map, ignores
  the window, and does not see inclusions — so invoice `373040` (the emoji-tagged
  400k, explicitly included) would be missing;
- shape mismatch: `matches-boost?` reads `:boostagram/message`/`:boostagram/episode`
  while contribution rows carry `:contribution/episode` and no message.

**Decision: the sheet's campaign line comes from `campaigns/progress` at the same
cutoff as everything else.** One number, computed by the meter, printed as a
subset:

```
of which #700club: N boosts, X sats   (meter at cutoff, not re-derived)
```

Report both. The campaign is a subset of the year, not additional money.

---

## 7. The Sunday pull — frozen artifact

Numbers drift while the show runs. The pull must be a **single immutable
artifact** used for every on-air number.

`boosties/window` currently sets `:to` to *now* and the HTTP cache lives 60s, so
there is no fixed endpoint. The pull therefore:

1. checks all three ingest rails last completed successfully (LND, Zaprite,
   Memberful/R2) — a late sync can move a board that was already checked;
2. computes once, saves the full JSON payload plus the identity/alias revision;
3. prints the cutoff: `2026 through <date time tz>`, never "final year";
4. prints the merge list with per-variant evidence (app, dates, counts) so a
   human can veto a plausible-looking wrong merge, not just an absurd one;
5. reconciles: totals before merging == totals after merging (events, sats,
   cents); app buckets including other/missing == 966;
6. compares against the campaign meter at the same cutoff;
7. keeps the saved payload as the rollback path: a challenged merge is corrected
   by editing the alias list and regenerating from the same input.

---

## 8. Corrections applied from review

- `sender_name_normalized` is normalised at ingest, not raw client text (`db/normalize-name`).
- `local_part@app` is an observed pattern, not enforced.
- "Canonicalising in Datalog is impossible" — withdrawn; rejected on semantics instead.
- Current `:by-count` is sat-only; making it all-types is a stated change.
- Current weeks are `quot(epoch, 604800)` buckets, not calendar weeks.
- `matches-boost?` is the report-row predicate, **not** the meter's membership rule.
- "329 → 300 people" is 300 *candidate* identities pending review, and excess rows ≠ split people.
- Podverse's share is 12.9% of boost sats (≈12% only if stream sats are in the denominator).

---

## 9. Open questions still open

1. Which alias entries need a human ruling — is the greg merge confirmed?
2. Member-free board: rank by count or by weeks?
3. Are the optional colour boards (biggest single boost, most-boosted episode) in
   or out? Both need a stated definition before they can be announced.
