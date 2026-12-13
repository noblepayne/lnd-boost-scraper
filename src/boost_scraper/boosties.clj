(ns boost-scraper.boosties
  "Boosties — leaderboard lens over the accounting core.

   Built on `contributions` (see docs/campaign-goal-spec.md §2) rather than its
   own queries, so the segment can never disagree with the report:
   sats, fiat and member boosts are kept as distinct money streams and the
   endpoint says which is which.

   Identity: rows are folded by `identity/key-of`, so one listener with several
   handles is one person. Boosts fold per event (a few hundred a year, and weeks
   must union across variants); streams keep the server-side rollup, where count
   and sats are additive and weeks are never asked for.

   Boards:
   - sats    : on-chain/Lightning sat boosts (integer sats)
   - fiat    : dollar-denominated web boosts (integer cents, shown as USD)
   - members : member-free boosts (presence, no per-boost value)
   - biggest : the single largest boost on each rail, never compared across them
   - episodes: most-boosted episode by count, unknown/untitled excluded

   Streams are counted in totals (they are real sats) but deliberately NOT
   ranked: the segment has no streamer leaderboard. Removing it kept the
   ambient listen-through in the combined figure while dropping a board nobody
   reads.

   Sats and fiat are never summed. USD is cents/100 exactly (no price feed), so
   the segment cannot drift with the BTC rate."
  (:require [boost-scraper.contributions :as c]
            [boost-scraper.identity :as identity]
            [clojure.string :as str])
  (:import [java.time Instant ZoneId ZonedDateTime]
           [java.time.temporal IsoFields]))

(def default-since
  "2026-01-01T00:00 America/Los_Angeles (= 2026-01-01T08:00Z). The Boosties
   window is the current year in the show's timezone: everything from Jan 1
   inclusive, i.e. nothing from 2025-12-31T23:59:59-08:00 or earlier."
  1767254400)

(def ^:private show-zone (ZoneId/of "America/Los_Angeles"))

(def ^:private cache
  "Segment endpoint cache: {key [epoch-seconds payload]}. A boosties board is
   read a handful of times per episode; recomputing 38k stream rows per request
   is wasted work. TTL keeps it fresh for on-air use."
  (atom {}))

(def ^:private cache-ttl-seconds 60)

(defn- cache-key [{:keys [regex since-epoch until-epoch limit include-self?]}]
  [(str regex) (long (or since-epoch default-since)) (long (or until-epoch 0))
   (long (or limit 10)) (boolean include-self?)])

(defn- iso-week
  "ISO week as [week-based-year week-of-year] in the show's timezone.

   Replaces the old `epoch / 604800` bucket, which split weeks on an arbitrary
   grid rather than calendar boundaries."
  [epoch]
  (let [z (ZonedDateTime/ofInstant (Instant/ofEpochSecond (long epoch)) show-zone)]
    [(.get z IsoFields/WEEK_BASED_YEAR) (.get z IsoFields/WEEK_OF_WEEK_BASED_YEAR)]))

(defn- window
  "Upper bound is `until-epoch` when supplied, so a published sheet can be
   reproduced exactly; otherwise now."
  [since-epoch until-epoch]
  {:from (long (or since-epoch default-since))
   :to (long (or until-epoch (quot (System/currentTimeMillis) 1000)))})

(defn- with-usd [row]
  (assoc row :usd (/ (double (:fiat-cents row)) 100.0)))

;; ---------------------------------------------------------------------------
;; Folding by identity
;; ---------------------------------------------------------------------------

(defn- fold-events
  "One row per person from contribution maps.

   Weeks are unioned across a person's handles, not summed: two variants used in
   the same week is one week of showing up."
  [cs]
  (let [wrapped (mapv (fn [c] {:handle (:contribution/handle c) :c c}) cs)
        groups (identity/group wrapped)]
    (->> groups
         (map (fn [{:keys [key handle class rows]}]
                (let [cs (map :c rows)]
                  {:key key
                   :handle handle
                   :handle-class class
                   :count (count cs)
                   :sats (reduce + 0 (map :contribution/sats cs))
                   :fiat-cents (reduce + 0 (remove nil? (map :contribution/fiat-cents cs)))
                   :weeks (count (into #{} (map (comp iso-week :contribution/occurred-at) cs)))})))
         vec)))

(defn- fold-rows
  "One row per person from pre-aggregated handle rows (used for streams).

   Count and sats are additive; there are no weeks on this path because the
   stream rollup does not carry timestamps, and no board asks for them."
  [rows]
  (let [wrapped (mapv (fn [r] {:handle (:handle r) :r r}) rows)
        groups (identity/group wrapped)]
    (->> groups
         (map (fn [{:keys [key handle class rows]}]
                (let [rs (map :r rows)]
                  {:key key
                   :handle handle
                   :handle-class class
                   :count (reduce + 0 (map :count rs))
                   :sats (reduce + 0 (map :sats rs))
                   :fiat-cents 0})))
         vec)))

(defn- identity-merges
  "Variants that were folded into one person, for the sheet's audit line.

   Only groups spanning more than one raw handle; one row each, with the counts
   so a human can judge whether the merge is plausible."
  [cs]
  (->> cs
       (map (fn [c] {:handle (:contribution/handle c)}))
       identity/group
       (filter (fn [g] (> (count (distinct (map :handle (:rows g)))) 1)))
       (mapv (fn [g]
               {:handle (:handle g)
                :variants (->> (:rows g) (map :handle) frequencies
                               (sort-by (fn [[h n]] [(- n) h]))
                               (mapv (fn [[h n]] [h n])))}))))

(defn- ranked
  "Rows rankable on a leaderboard: named handles only. The anonymity bucket is
   excluded here and reported separately — its money still counts in totals."
  [rows]
  (filter #(= :named (:handle-class %)) rows))

(defn- anonymous-total
  "The anonymity bucket's contribution, reported as one line.
   `:auto` handles (user####) are excluded from rankings too, but they are a
   different phenomenon and stay out of this number."
  [rows]
  (let [anon (filter #(= :anonymous (:handle-class %)) rows)]
    {:events (reduce + 0 (map :count anon))
     :sats (reduce + 0 (map :sats anon))
     :fiat-cents (reduce + 0 (map :fiat-cents anon))}))

(defn- rank
  [rows k limit]
  (take limit (sort-by (juxt k :handle) #(compare %2 %1) rows)))

(defn- summary
  "Public-facing totals shape (events/sats/fiat-cents/people)."
  [cs]
  (let [t (c/totals cs)]
    {:events (:count t)
     :sats (:sats t)
     :fiat-cents (:fiat-cents t)
     :people (:people t)}))

;; ---------------------------------------------------------------------------
;; Boards that are not simple rankings
;; ---------------------------------------------------------------------------

(def ^:private untitled?
  #{"untitled episode" "unknown episode" ""})

(defn- biggest
  "The single largest boost on a rail, with ties reported rather than hidden.

   Sats and fiat are separate calls: there is no honest way to rank one against
   the other without inventing a conversion policy.

   Rows with no value on this rail are skipped rather than compared: a typed
   fiat row whose cents are zero arrives as nil, and `max` over nil throws."
  [cs k]
  (let [cs (remove #(nil? (k %)) cs)]
    (when (seq cs)
      (let [top (apply max (map k cs))
          ties (filter #(= top (k %)) cs)
          first-one (first (sort-by :contribution/occurred-at ties))]
      {:handle (:contribution/handle first-one)
       :at (:contribution/occurred-at first-one)
       :episode (:contribution/episode first-one)
       :ties (count ties)
       :sats (when (= :sat (:contribution/type first-one)) (:contribution/sats first-one))
       :fiat-cents (when (= :fiat (:contribution/type first-one)) (:contribution/fiat-cents first-one))
         :usd (when (= :fiat (:contribution/type first-one))
                (/ (double (:contribution/fiat-cents first-one)) 100.0))}))))

(defn- by-episode
  "Most-boosted episodes by count. Labels that identify no episode are excluded —
   otherwise a blank label wins the award."
  [cs limit]
  (->> cs
       (remove #(untitled? (str/lower-case (str/trim (str (:contribution/episode %))))))
       (group-by :contribution/episode)
       (map (fn [[ep xs]]
              {:episode ep
               :count (count xs)
               :sats (reduce + 0 (map :contribution/sats xs))}))
       (sort-by (juxt (comp - :count) :episode))
       (take limit)
       vec))

;; ---------------------------------------------------------------------------

(defn leaderboard
  "Convenience lens: sat boosts aggregated per person, highest sats first.

   Kept for callers and tests that want the original shape. Deliberately does
   not filter to `ranked`: it reports what it is asked for, including the
   anonymity bucket, and the boards above do the ranking."
  [conn {:keys [regex since-epoch until-epoch include-self?]}]
  (let [{:keys [from to]} (window since-epoch until-epoch)]
    (->> (c/contributions conn {:from from :to to
                                :show-regex regex
                                :actions #{:boost}
                                :exclude-self? (not include-self?)})
         (filter #(= :sat (:contribution/type %)))
         fold-events
         (sort-by (juxt (comp - :sats) :handle))
         (map (fn [r] {:sender (:handle r) :count (:count r) :sats (:sats r)})))))

(declare payload)

(defn cached-payload
  "`payload` with a short TTL cache (60s). Use this from the HTTP layer."
  [conn opts]
  (let [k (cache-key opts)
        now (quot (System/currentTimeMillis) 1000)
        [at v] (get @cache k)]
    (if (and v (< (- now at) cache-ttl-seconds))
      v
      (let [p (payload conn opts)]
        (swap! cache assoc k [now p])
        p))))

(defn payload
  "The full Boosties payload.

   opts :: {:regex :since-epoch :until-epoch :limit :include-self?}

   `:until-epoch` freezes the window for a published sheet; without it the
   window ends now."
  [conn {:keys [limit since-epoch until-epoch include-self?] :or {limit 10} :as opts}]
  (let [limit (long limit)
        {:keys [from to]} (window since-epoch until-epoch)
        self-excluded? (not include-self?)
        contributions (c/contributions conn {:from from :to to
                                             :show-regex (:regex opts)
                                             :actions #{:boost}
                                             :exclude-self? self-excluded?})
        streams (c/aggregate-by-handle conn {:from from :to to
                                             :show-regex (:regex opts)
                                             :action :stream
                                             :exclude-self? self-excluded?})
        sat-boosts (filter #(= :sat (:contribution/type %)) contributions)
        fiat-boosts (filter #(= :fiat (:contribution/type %)) contributions)
        member-boosts (filter #(= :member-free (:contribution/type %)) contributions)
        sat-rows (fold-events sat-boosts)
        fiat-rows (map with-usd (fold-events fiat-boosts))
        member-rows (fold-events member-boosts)
        stream-rows (fold-rows streams)
        ;; `c/totals` counts distinct RAW handles, which is the pre-fold number.
        ;; Every published people count is recomputed from folded rows instead,
        ;; or one listener with two app handles inflates the audience.
        named-count (fn [rows] (count (filter #(= :named (:handle-class %)) rows)))
        sat-t (assoc (summary sat-boosts) :people (named-count sat-rows))
        fiat-t (assoc (summary fiat-boosts) :people (named-count fiat-rows))
        member-t (assoc (summary member-boosts) :people (named-count member-rows))
        stream-t {:events (reduce + 0 (map :count stream-rows))
                  :sats (reduce + 0 (map :sats stream-rows))
                  :fiat-cents 0
                  :people (named-count stream-rows)}
        people (count (into #{} (comp (filter #(= :named (:handle-class %))) (map :key))
                            (concat sat-rows stream-rows)))]
    {:show-regex (str (:regex opts ".*"))
     ;; Digest of the identity rules this server actually applied, so a published
     ;; sheet names the rules behind its numbers rather than its own checkout.
     :identity-revision (identity/revision (identity/load-config))
     :since from
     :until to
     :limit limit
     :front-runner (first (rank (ranked sat-rows) :sats limit))
     :by-sats (vec (rank (ranked sat-rows) :sats limit))
     :by-count (vec (rank (ranked sat-rows) :count limit))
     ;; Consistency over volume: for a non-paying boost, "showed up in N distinct
     ;; ISO weeks" is the thing worth saying on air.
     :by-weeks (vec (rank (ranked member-rows) :weeks limit))
     :fiat {:by-amount (vec (rank (ranked fiat-rows) :fiat-cents limit))
            :by-count (vec (rank (ranked fiat-rows) :count limit))}
     :members {:by-count (vec (rank (ranked member-rows) :count limit))
               :by-weeks (vec (rank (ranked member-rows) :weeks limit))}
     :biggest {:sats (biggest sat-boosts :contribution/sats)
               :fiat (biggest fiat-boosts :contribution/fiat-cents)}
     :episodes (by-episode contributions limit)
     ;; Audit evidence: what the fold asserted, so the sheet can print it and a
     ;; human can veto a plausible-looking wrong merge before air.
     :merges (identity-merges contributions)
     :anonymous (anonymous-total (concat sat-rows fiat-rows member-rows stream-rows))
     :totals {:boosts sat-t
              :fiat fiat-t
              :members member-t
              :streams stream-t
              :combined {:sats (+ (:sats sat-t) (:sats stream-t))
                         :events (+ (:events sat-t) (:events stream-t))
                         :people people}}}))
