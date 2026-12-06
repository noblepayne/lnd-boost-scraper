# Campaign tag normalisation — spec

Status: **proposed, not implemented.**

Trigger: a 400,000-sat boost from `thedudeabides` on 2026-12-06 read
`#️⃣🕖🕛🕛🕺` and was not counted. The person plainly meant the 700 club. The tag
was fine to a human and invisible to the matcher.

---

## 1. The decision that matters

**Campaign membership becomes a function of rendered text, not of bytes.**

Today `message-match?` is a case-insensitive substring test over raw codepoints:

```clojure
(str/includes? (str/lower-case (str message)) (str/lower-case (str tag)))
```

That treats text as bytes. A listener using an emoji keyboard produces legal text
with the same meaning and different bytes, and the rule silently says no. For a
fundraising tag that costs real money, so we match what a reader sees.

**Scope: membership only.** The stored message is never rewritten, never
normalised in the database, and the artifact keeps publishing what arrived. Only
the *test* changes. Reverting this must never require touching data.

---

## 2. What "rendered" means

Normalisation happens in one pure function, applied to **both** the message and
the configured tag before comparison:

| Input | Rule | Example |
|---|---|---|
| Keycap sequences `base VS16? U+20E3` | base becomes its ASCII char | `#️⃣` → `#`, `7️⃣` → `7` |
| Compatibility digits (NFKC) | full-width/keycap digits fold to ASCII | `７` → `7` |
| Invisible format chars (Cf) | stripped | ZWJ, BOM, soft hyphen |
| Case | lower-cased | `#700CLUB` → `#700club` |
| Everything else | untouched | `🕖`, punctuation, emoji |

Then the existing containment test runs on the normalised pair.

**Deliberately not included: clock faces, circled digits, and other ideographs.**
`🕖` looks like a seven and is not one; a machine that guesses at pictogram
numerals will eventually count a boost nobody intended. The line is: normalise
what Unicode says is a *presentation variant of a character* (keycaps,
compatibility forms, invisible joiners); do not interpret pictures.

That means **`#️⃣🕖🕛🕛🕺` normalises to `#🕖🕛🕛🕺` and still does not contain
`700`.** This spec does not make that boost count. See §6.

---

## 3. Where it applies

One pure function, two call sites, no duplication:

- `message-match?` (membership in `tagged-ids`)
- `matches-boost?` (the report's row markers)

Both go through the same normaliser, so the meter and the report cannot disagree
about what counts.

**Not** touched:

- The web form's check (`functions/_lib/orders.ts`). It requires the listener to
  have the literal tag in the box before checkout, and the picker appends the
  canonical string. Normalising there would let someone buy a "campaign" boost
  with a message the scraper then declines — worse than a clear error.
- Storage, the artifact contract, and `recent`.

---

## 4. Backdating

**Backdating is free, because nothing was ever stored.** Membership is computed
from the message on every publish; it is not a flag written at ingest. Fix the
predicate and the next publish recounts history by itself.

That is a design property worth keeping: campaign membership must never become a
materialised field, or every fix like this turns into a migration.

Verification for the backdate: publish once after deploy, then confirm the meter
total equals a fresh query over the window reconstructed independently (the
report's `## Campaigns` line is that oracle).

---

## 5. Tests — each named for the divergence it must catch

The rule from the doctrine: a test that *can* fail may still be blind. Each test
below names the behaviour it protects and must be seen failing on a seeded defect.

| Test | Divergence it catches | Seed that proves it |
|---|---|---|
| keycap digit matches | `7️⃣` folds to `7` | remove keycap rule → fails |
| keycap hash matches | `#️⃣` folds to `#` | remove keycap rule → fails |
| full-width digit matches | `７００` folds | remove NFKC → fails |
| ZWJ/VS stripped | tag split by an invisible char still matches | remove Cf strip → fails |
| negative: `#700club7` still matches | containment semantics preserved, not exact-match | tighten to equality → fails |
| negative: `#701club` does not match | no false positive from digit folding | fold all digits to one class → fails |
| negative: `🕖` is not `7` | pictograms are not numerals | add clock-face map → fails |
| meter and report agree | the two call sites use one predicate | diverge them → fails |

The last one is the load-bearing integration check: assert the campaign total
computed by `campaigns/progress` equals the sum the report labels, on a fixture
containing emoji, keycap, full-width and plain variants.

---

## 6. What this does NOT fix, and the decision left open

The trigger boost still would not count, because `🕖🕛🕛` is a clock face and two
twelve o'clocks, not keycap digits. There are three honest options:

1. **Ship §2 and tell `thedudeabides` their tag was the problem.** Their boost
   stays uncounted unless they re-boost with a real tag. Clean, and consistent
   with "the tag is the contract."
2. **Ship §2 and hand-count this one boost** via a one-off. Needs an explicit
   mechanism (a per-campaign `:campaign/manual-inclusions` list of identifiers),
   which is a permanent escape hatch for a single event — the kind of thing that
   grows into unmaintainable special cases.
3. **Interpret pictogram numerals** (a small mapping: clock faces, circled
   digits). This is the only option that makes that boost count by rule, and it
   is also the one most likely to count somebody's random emoji by accident.

**Recommendation: 1.** Do the general fix, which is defensible and helps the next
person with a keycap keyboard, and name the clock-face case as out of scope. If
Wes wants that specific 400k counted, option 2 with an explicit, auditable list
is the least gross way — and it should be visible in the report as a manual
addition rather than blended into the organic total.

---

## 7. Rollout

1. Predicate + tests (scraper only; no web-boost change).
2. Deploy scraper. Membership recomputes on the next publish — **no migration,
   no backfill command, nothing to backdate**.
3. Verify: meter `raised.contributions` rises by exactly the number of newly
   matching boosts, and the report's `## Campaigns` line agrees.
