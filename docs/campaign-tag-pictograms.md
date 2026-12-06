# Campaign tag — pictogram numerals

Status: **appendix to `campaign-tag-normalisation.md`; proposal, not implemented.**

Question: what would it actually look like to interpret pictogram numerals, and
could we run it for a while?

---

## What the mapping would be

Small and finite. Unicode lays these out regularly, which is the only reason this
is even discussable.

**Clock faces** — `U+1F550`–`U+1F567`, 24 codepoints, perfectly regular:

| | | | | | | | | | | | |
|---|---|---|---|---|---|---|---|---|---|---|---|
|🕐 1|🕑 2|🕒 3|🕓 4|🕔 5|🕕 6|🕖 7|🕗 8|🕘 9|🕙 10|🕚 11|🕛 12|
|🕜 1|🕝 2|🕞 3|🕟 4|🕠 5|🕡 6|🕢 7|🕣 8|🕤 9|🕥 10|🕦 11|🕧 12|

Index arithmetic, no table: `(U+1F550 + n)` → `((n mod 12) + 1)` as a decimal
string. So `🕖` → `7`, `🕛` → `12`. **Note that already breaks the message**:
`🕖🕛🕛` becomes `7 12 12`, not `700`. The gentle derangement in their tag is *two
twelve-o'clocks for two zeros*, which no clock mapping produces.

**Circled digits** — `U+2460`–`U+2473` (①–⑳), `U+24EA` (⓪), `U+2776`–`U+2793`
(❶–❿ in negative form). Regular, index arithmetic, still not `0`.

**Keycap digits** — already covered by the main spec (`7️⃣` → `7`) and are the only
pictographic form where the underlying character genuinely *is* a digit.

---

## What it would take to make that specific boost count

The clock faces give `7 12 12`. To get `700` you need rules of the shape "a clock
striking twelve is a zero", which is not a numeral interpretation — it's a guess
about intent, and it would make `🕛🕛` count as `00` in every message from then on.
Any string with two midnight clocks becomes a 700 mention.

I could write it. It would be the least defensible thing in the codebase, and the
first time it counts a boost that wasn't meant, the fix gets expensive because
somebody already told the listener it counted.

---

## The "for a while" idea, which is the real question

Wes asked whether we could do it for a limited time. Here is the honest shape of
that, and it is a good instinct: **bounded is exactly right.** What we do not want
is a suggestion exposed to ~4 million potential inputs with no expiry.

But a *time* box is the wrong boundary — it guards against tomorrow's false
positives while doing nothing about the one in front of us. The better boundary is
**an explicit, auditable list of individual boosts**, not a rule.

### Option W — per-boost inclusion (recommended if it must count)

Add to the campaign config:

```clojure
:campaign/include [{:invoice/identifier "…"          ; or :zaprite/order or :db/id
                    :reason "tag written as #️⃣🕖🕛🕛🕺"
                    :by "wes" :at 1796585945}]
```

- Membership: `(or tagged? on-episode? included?)`.
- Membership is computed per publish, so this backdates for free like everything
  else — no migration.
- It appears in the report as a **manual addition**, visibly separate from the
  organic total, so nobody has to wonder later why the number is 400k off.
- Deleting the entry removes it. No code path exists for "this rule is still
  matching things we forgot about."

The refusal this encodes: *we will count a person's intent we can verify, but we
will not ship a matcher that guesses.*

---

## Recommendation

1. Ship the main spec's normalisation (keycaps, compatibility forms, invisible
   characters). That is right on its own merits and costs nothing.
2. Do **not** ship pictogram-number interpretation — not even time-boxed. The
   clock-face arithmetic does not produce `700` anyway, so it would buy nothing
   here and only create risk elsewhere.
3. If that 400k should count, use Option W: one line of config naming the exact
   boost, visible in the report as a manual addition.

The rule of thumb: normalise what Unicode says is the same character; never
interpret what a picture means.
