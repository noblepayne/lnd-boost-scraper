(ns boost-scraper.identity
  "Who is a person, for ranking purposes.

   Handles arrive as whatever the app sent. The same listener shows up as
   `name`, `name@fountain.fm`, and with different separators, because the local
   part is the human's choice and the namespace is the app's.

   The design rule, after review: **only merge what the data actually
   establishes.**

   - Strip a *whitelisted* app namespace. Not any `@domain`: `alice@gmail.com`
     and `alice@proton.me` are not the same person, and nothing in the data says
     a domain is an app. Today exactly one app domain appears (`fountain.fm`,
     96,219 boosts); the whitelist is explicit so adding one stays a decision.
   - Separator variants (`bob smith` / `bobsmith`) are NOT merged by rule. They
     can be different people, so they go in the curated alias map, reviewed once.
   - Never merge across handle classes, by construction: grouping is keyed on
     `[key class]`. `anonymous!` is :named while `anonymous` is the bucket;
     `N/A` is :auto while `na` is :named.
   - An empty key is never a person.

   Computed, not stored, so a rule change applies retroactively — the property
   campaign membership already has."
  (:require [boost-scraper.contributions :as c]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def ^:private aliases-resource "boosties-aliases.edn")

(def empty-config {:aliases {} :split #{} :display {}})

(defn load-config
  "Curated alias config, or defaults when the file is absent.

   Shape: {:aliases {\"gregthelawyer@fountain.fm\" \"greg the lawyer\"}
           :split   #{\"bob smith\"}
           :display {\"greg the lawyer\" \"Greg\"}}"
  []
  (if-let [url (io/resource aliases-resource)]
    (merge empty-config (edn/read-string (slurp url)))
    empty-config))

(defn- base
  "Syntactic normalisation: trim, lowercase, strip a known app namespace.

   `strip-app-domain` and the domain whitelist live in `contributions` because
   host exclusion needs the same primitive; one definition, two callers."
  [handle]
  (some-> handle str str/trim str/lower-case c/strip-app-domain))

(defn key-of
  "Canonical identity key for a handle, or nil when it establishes no person.

   Keys are for grouping only; they are never displayed."
  ([handle] (key-of handle (load-config)))
  ([handle {:keys [aliases split]}]
   (let [raw (some-> handle str str/trim str/lower-case)
         b (base handle)
         ;; A curated alias may be written either way; look both up so an entry
         ;; keyed `name@fountain.fm` is not silently dead after domain stripping.
         mapped (or (get aliases raw) (get aliases b) b)]
     (when (and (some? mapped) (not (str/blank? mapped))
                (not (contains? (or split #{}) raw))
                (not (contains? (or split #{}) b)))
       mapped))))

(defn class-of
  "Ranking class of a key. Delegates to the accounting core so anonymous / auto /
   named has exactly one definition."
  [k]
  (when k (c/handle-class k)))

(defn- display-handle
  "On-air form of a handle.

   Prefer the most-used variant without an app domain; ties broken
   alphabetically. When every variant carries one (a listener who only ever used
   Fountain), drop the domain for display — `spooky_satcom@fountain.fm` is not a
   name you read out. Only whitelisted app domains are stripped, so a real email
   address still shows in full."
  [handles-classes]
  (let [unsuffixed (not-empty (remove #(str/includes? % "@") (keys handles-classes)))
        pool (or unsuffixed (keys handles-classes))
        chosen (->> pool (sort-by (fn [h] [(- (get handles-classes h)) h])) first)]
    (c/strip-app-domain chosen)))

(defn group
  "Fold rows by identity key, one entry per person.

   rows   : seq of maps carrying :handle       (all other keys are preserved)
   config : {:aliases :split :display}

   Returns [{:key :class :handle :rows}] with `:handle` ready for display.

   Class comes from the key (`class-of`), so a fold can never span the anonymous
   bucket, the auto bucket, and a named person: distinct keys stay distinct."
  ([rows] (group rows (load-config)))
  ([rows config]
   (let [config (merge empty-config config)]
     (->> rows
          (group-by (fn [row] (key-of (:handle row) config)))
          (mapv (fn [[k rs]]
                  (let [handles (frequencies (map :handle rs))]
                    {:key k
                     ;; A blank handle is the anonymity bucket, not a fourth
                     ;; class: its money must reconcile with `anonymous`.
                     :class (or (class-of k) :anonymous)
                     :handle (if (nil? k)
                               "anonymous"
                               (or (get (:display config) k) (display-handle handles)))
                     :rows rs})))))))

(defn revision
  "Short stable digest of the identity rules in force.

   Published with a sheet so a merge dispute is answerable: the number names the
   rules that produced it, taken from the server that computed it."
  [config]
  (let [ordered (into (sorted-map)
                      (map (fn [[k v]] [k (if (set? v) (vec (sort v)) v)]) config))
        d (.digest (java.security.MessageDigest/getInstance "SHA-256")
                   (.getBytes (pr-str ordered) "UTF-8"))]
    (subs (apply str (map #(format "%02x" %) d)) 0 12)))
