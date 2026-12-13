(ns boost-scraper.boosties-test
  (:require [boost-scraper.boosties :as boosties]
            [boost-scraper.db :as db]
            [boost-scraper.test-utils :as test-utils]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [datalevin.core :as d]))

(def ^:dynamic *conn* nil)

(defn- delete-dir [dir]
  (when (.exists (java.io.File. dir))
    (test-utils/delete-dir-recursively dir)))

(defn- each-test-db [f]
  (let [dir (str "/tmp/test-boosties-" (java.util.UUID/randomUUID))
        conn (d/get-conn dir db/schema)]
    (try
      (binding [*conn* conn] (f))
      (finally
        (d/close conn)
        (Thread/sleep 50)
        (delete-dir dir)))))

(use-fixtures :each each-test-db)

(defn- make-boost
  [{:keys [sender podcast action sats type cents epoch identifier episode app]
    :or   {podcast "LINUX Unplugged" action "boost" type :sat
           ;; 2026-06-01T00:00Z — comfortably inside the default 2026 window
           epoch 1780272000
           identifier (str "t-" (java.util.UUID/randomUUID))}}]
  (cond-> {:invoice/identifier identifier
           :invoice/creation_date epoch
           :boostagram/action action
           :boostagram/podcast podcast
           :boostagram/sender_name_normalized sender
           :boostagram/value_sat_total (or sats 0)
           :boostagram/type type
           :boostagram/episode (or episode "693: Two Cities, One Linux")
           :scraper/source "lnd"}
    cents (assoc :boostagram/amount_fiat_cents cents)
    app (assoc :boostagram/app_name app)))

(defn- insert! [rows] (d/transact! *conn* (mapv make-boost rows)))

;; ---------------------------------------------------------------------------
;; leaderboard (compat lens)
;; ---------------------------------------------------------------------------

(deftest test-leaderboard-basic
  (insert! [{:sender "alice" :sats 1000}
            {:sender "alice" :sats 500}
            {:sender "bob" :sats 300}])
  (let [rows (boosties/leaderboard *conn* {:regex "(?i).*unplugged.*"})]
    (testing "aggregates sats and counts per handle"
      (is (= [["alice" 2 1500] ["bob" 1 300]]
             (mapv (juxt :sender :count :sats) rows))))))

(deftest test-leaderboard-excludes-self-and-other-shows
  (insert! [{:sender "alice" :sats 1000}
            {:sender "chrislas" :sats 9999}
            {:sender "noblepayne" :sats 9999}
            {:sender "alice" :sats 500 :podcast "Coder Radio"}])
  (testing "self-boosts dropped by default"
    (is (= #{"alice"} (into #{} (map :sender)
                            (boosties/leaderboard *conn* {:regex "(?i).*unplugged.*"})))))
  (testing "other shows excluded by the regex"
    (is (= 1000 (:sats (first (boosties/leaderboard *conn* {:regex "(?i).*unplugged.*"}))))))
  (testing "include-self? opts back in"
    (is (= #{"alice" "chrislas" "noblepayne"}
           (into #{} (map :sender)
                 (boosties/leaderboard *conn* {:regex "(?i).*unplugged.*"
                                               :include-self? true}))))))

(deftest test-leaderboard-since-window
  (insert! [{:sender "old" :sats 100 :epoch 1600000000}
            {:sender "last-year" :sats 150 :epoch 1767225600}   ; 2026-01-01 00:00Z = 2025-12-31 16:00 LA
            {:sender "new" :sats 200 :epoch 1780272000}])       ; 2026-06-01Z
  (testing "default window is 2026 in LA: New Year's Eve Pacific is excluded"
    (is (= ["new"] (mapv :sender (boosties/leaderboard *conn* {:regex "(?i).*unplugged.*"})))))
  (testing "an explicit since overrides the default"
    (is (= #{"last-year" "new"}
           (into #{} (map :sender)
                 (boosties/leaderboard *conn* {:regex "(?i).*unplugged.*"
                                               :since-epoch 1767225600}))))))

;; ---------------------------------------------------------------------------
;; payload — sats / fiat / members / streams are separate streams
;; ---------------------------------------------------------------------------

(deftest test-payload-sats-board
  (insert! [{:sender "alice" :sats 1000}
            {:sender "alice" :sats 500}
            {:sender "bob" :sats 900}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*" :limit 5})]
    (testing "front runner is the sats leader"
      (is (= "alice" (get-in p [:front-runner :handle])))
      (is (= 1500 (get-in p [:front-runner :sats]))))
    (testing "both orderings present"
      (is (= ["alice" "bob"] (mapv :handle (:by-sats p))))
      (is (= ["alice" "bob"] (mapv :handle (:by-count p)))))
    (testing "totals"
      (is (= {:events 3 :sats 2400 :fiat-cents 0 :people 2}
             (:boosts (:totals p)))))))

(deftest test-payload-fiat-is-separate
  (insert! [{:sender "alice" :sats 1000}
            {:sender "fred" :type :fiat :cents 20000}
            {:sender "fred" :type :fiat :cents 5000}
            {:sender "gina" :type :fiat :cents 7500}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*" :limit 5})]
    (testing "fiat ranked by amount, expressed in cents and USD"
      (is (= ["fred" "gina"] (mapv :handle (get-in p [:fiat :by-amount]))))
      (is (= 25000 (get-in p [:fiat :by-amount 0 :fiat-cents])))
      (is (= 250.0 (get-in p [:fiat :by-amount 0 :usd]))))
    (testing "fiat never leaks into the sats boards"
      (is (= ["alice"] (mapv :handle (:by-sats p))))
      (is (= 1000 (get-in p [:totals :boosts :sats])))
      (is (= 32500 (get-in p [:totals :fiat :fiat-cents]))))
    (testing "combined is sats-only (fiat stays separate by design)"
      (is (= 1000 (get-in p [:totals :combined :sats]))))))

(deftest test-payload-members-board
  (insert! [{:sender "mel" :type :member-free :sats 0 :epoch 1780272000}
            {:sender "mel" :type :member-free :sats 0 :epoch (+ 1780272000 604800)} ; next week
            {:sender "mel" :type :member-free :sats 0 :epoch (+ 1780272000 604800 60)}
            {:sender "ned" :type :member-free :sats 0 :epoch 1780272000}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*" :limit 5})]
    (testing "members ranked by count and by consistency (distinct weeks)"
      (is (= ["mel" "ned"] (mapv :handle (get-in p [:members :by-count]))))
      (is (= 3 (get-in p [:members :by-count 0 :count])))
      (is (= 2 (get-in p [:members :by-weeks 0 :weeks]))))
    (testing "member boosts carry no sats and no fiat"
      (is (= 0 (get-in p [:totals :members :sats])))
      (is (= 0 (get-in p [:totals :members :fiat-cents]))))
    (testing "member people are counted"
      (is (= 2 (get-in p [:totals :members :people]))))))

(deftest test-payload-streams-separate
  (insert! [{:sender "alice" :sats 1000}
            {:sender "carol" :action "stream" :sats 10}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*" :limit 5})]
    (testing "streams are counted but no longer ranked"
      (is (nil? (:streams p)) "no streamer leaderboard in the payload"))
    (testing "combined v4v includes streams but not fiat"
      (is (= 1010 (get-in p [:totals :combined :sats])))
      (is (= 2 (get-in p [:totals :combined :events]))))))

(deftest test-payload-limit-applies-to-boards-not-totals
  (insert! (for [i (range 10)] {:sender (str "booster" i) :sats (inc i)}))
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*" :limit 3})]
    (testing "boards truncated"
      (is (= 3 (count (:by-sats p)))))
    (testing "totals cover everyone"
      (is (= 10 (get-in p [:totals :boosts :people])))
      (is (= 55 (get-in p [:totals :boosts :sats]))))))

(deftest test-anonymous-is-counted-but-never-ranked
  (insert! [{:sender "alice" :sats 1000}
            {:sender "anonymous" :sats 5000}
            {:sender "anonymous" :sats 500 :epoch 1780272001}
            {:sender "user183420225038226" :sats 300}
            {:sender "anonymous" :type :fiat :cents 1000 :epoch 1780272002}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*" :limit 5})]
    (testing "the anonymity bucket never occupies a leaderboard slot"
      (is (= ["alice"] (mapv :handle (:by-sats p))))
      (is (= ["alice"] (mapv :handle (:by-count p))))
      (is (not-any? #(= "anonymous" (:handle %)) (get-in p [:fiat :by-amount]))))
    (testing "but its money is still counted in totals"
      (is (= 6800 (get-in p [:totals :boosts :sats])) "1000 named + 5500 anon + 300 auto")
      (is (= 1000 (get-in p [:totals :fiat :fiat-cents]))))
    (testing "and reported as its own line"
      (is (= 5500 (get-in p [:anonymous :sats])))
      (is (= 3 (get-in p [:anonymous :events])) "2 sat boosts + 1 fiat boost")
      (is (= 1000 (get-in p [:anonymous :fiat-cents]))))
    (testing "people counts named humans only — not the bucket"
      (is (= 1 (get-in p [:totals :boosts :people]))))))

(deftest test-payload-defaults
  (insert! [{:sender "alice" :sats 100}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})]
    (testing "defaults: since 2026-01-01 (LA), limit 10"
      (is (= boosties/default-since (:since p)))
      (is (= 10 (:limit p))))))

;; ---------------------------------------------------------------------------
;; Identity: one listener, several handles
;; ---------------------------------------------------------------------------

(deftest test-one-person-across-app-handles
  (insert! [{:sender "alice" :sats 1000}
            {:sender "alice@fountain.fm" :sats 500}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})]
    (is (= 1 (count (:by-sats p))) "one person, not two")
    (is (= 1500 (:sats (first (:by-sats p)))))
    (is (= 2 (:count (first (:by-sats p)))))
    (is (= "alice" (:handle (first (:by-sats p))))
        "display prefers the variant without an app domain")))

(deftest test-weeks-union-across-handles
  ;; Two handles, both boosting in the SAME ISO week: that is one week of
  ;; showing up, not two. Summing per-handle week counts would say 2.
  (insert! [{:sender "alice" :type :member-free
             :epoch 1780272000                     ; 2026-06-01Z
             :episode "693: Two Cities, One Linux"}
            {:sender "alice@fountain.fm" :type :member-free
             :epoch (+ 1780272000 3600)}])         ; same day
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})]
    (is (= 1 (:weeks (first (:by-weeks p)))) "same week unions to 1")
    (is (= 2 (:count (first (get-in p [:members :by-count])))) "both boosts still count")))

(deftest test-weeks-count-distinct-iso-weeks
  (insert! [{:sender "alice" :type :member-free :epoch 1780272000}    ; week 23
            {:sender "alice" :type :member-free :epoch (+ 1780272000 (* 7 86400))}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})]
    (is (= 2 (:weeks (first (:by-weeks p)))))))

(deftest test-shared-alias-merges-curated-variants
  ;; The shipped aliases resource says these are one person.
  (insert! [{:sender "greg the lawyer" :sats 1000}
            {:sender "gregthelawyer@fountain.fm" :sats 500}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})]
    (is (= 1 (count (:by-sats p))))
    (is (= 1500 (:sats (first (:by-sats p)))))))

(deftest test-non-app-domain-is-not-stripped
  ;; alice@gmail.com is not an app namespace we recognise; it could be someone
  ;; else entirely. Never merge on the strength of an arbitrary domain.
  (insert! [{:sender "alice" :sats 1000}
            {:sender "alice@gmail.com" :sats 500}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})]
    (is (= 2 (count (:by-sats p))) "two rows, because nothing establishes one person")))

(deftest test-self-exclusion-survives-an-app-handle
  (insert! [{:sender "alice" :sats 1000}
            {:sender "noblepayne@fountain.fm" :sats 9999}])
  (testing "a host boosting from an app handle is still a host"
    (is (= ["alice"] (mapv :handle (:by-sats (boosties/payload *conn* {:regex "(?i).*unplugged.*"})))))))

;; ---------------------------------------------------------------------------
;; Biggest single boost, and episodes
;; ---------------------------------------------------------------------------

(deftest test-biggest-is-per-rail-and-reports-ties
  (insert! [{:sender "alice" :sats 100000}
            {:sender "bob" :sats 100000}          ; tie on the sat rail
            {:sender "carol" :type :fiat :sats 0 :cents 25000}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})]
    (testing "sat rail"
      (is (= 100000 (get-in p [:biggest :sats :sats])))
      (is (= 2 (get-in p [:biggest :sats :ties])) "a tie is reported, not hidden"))
    (testing "fiat rail is separate and never compared to sats"
      (is (= 25000 (get-in p [:biggest :fiat :fiat-cents])))
      (is (= 250.0 (get-in p [:biggest :fiat :usd])))
      (is (nil? (get-in p [:biggest :fiat :sats]))))))

(deftest test-most-boosted-episode-excludes-untitled
  (insert! [{:sender "a" :episode "" :sats 10}
            {:sender "b" :episode "" :sats 10}
            {:sender "c" :episode "Untitled Episode" :sats 10}
            {:sender "d" :episode "671: Windows Without Windows" :sats 10}
            {:sender "e" :episode "671: Windows Without Windows" :sats 10}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})]
    (is (= "671: Windows Without Windows" (:episode (first (:episodes p))))
        "a blank or untitled label must not win the award")
    (is (= 2 (:count (first (:episodes p)))))))

(deftest test-until-epoch-freezes-the-window
  (insert! [{:sender "early" :sats 100 :epoch 1780272000}
            {:sender "late"  :sats 200 :epoch 1790000000}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"
                                    :until-epoch 1785000000})]
    (is (= 1785000000 (:until p)))
    (is (= ["early"] (mapv :handle (:by-sats p))))
    (is (= 100 (:sats (first (:by-sats p)))))))

;; ---------------------------------------------------------------------------
;; Regressions from the implementation review
;; ---------------------------------------------------------------------------

(deftest test-people-count-folds-identities
  ;; The boards fold handles, but the year "people" figure came from the raw
  ;; handle count, so one listener with an app handle was counted twice. This
  ;; asserts the published number, which the earlier identity tests never did.
  (insert! [{:sender "alice" :sats 1000}
            {:sender "alice@fountain.fm" :sats 500}
            {:sender "bob" :sats 100}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})]
    (is (= 2 (count (:by-sats p))) "boards fold")
    (is (= 2 (get-in p [:totals :boosts :people]))
        "and the totals agree: alice is one person, not two")))

(deftest test-biggest-survives-a-typeless-value
  ;; A typed fiat row whose cents are zero arrives as nil; `max` over nil used to
  ;; throw and take the whole endpoint down.
  (insert! [{:sender "alice" :sats 5000}
            {:sender "bob" :type :fiat :sats 0 :cents 0}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})]
    (is (= 5000 (get-in p [:biggest :sats :sats])))
    (is (nil? (get-in p [:biggest :fiat]))
        "no positive fiat boost means no fiat winner, not an exception")))

(deftest test-weeks-are-iso-weeks-not-epoch-buckets
  ;; Sunday 2026-06-07 and Monday 2026-06-08 fall in the SAME epoch/604800
  ;; bucket (boundaries are Thursdays) but DIFFERENT ISO weeks. The old
  ;; implementation answers 1; ISO weeks answer 2.
  (insert! [{:sender "alice" :type :member-free :epoch 1780833600}
            {:sender "alice" :type :member-free :epoch 1780920000}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})]
    (is (= 2 (:weeks (first (:by-weeks p)))))))

(deftest test-blank-handles-are-anonymous-not-a-fourth-class
  (insert! [{:sender "" :sats 500}
            {:sender "alice" :sats 1000}])
  (let [p (boosties/payload *conn* {:regex "(?i).*unplugged.*"})
        anon (:anonymous p)]
    (is (= 1 (:events anon)) "the blank handle is reported as anonymous")
    (is (= 500 (:sats anon)))
    (is (= 1 (count (:by-sats p))) "and never ranked")))
