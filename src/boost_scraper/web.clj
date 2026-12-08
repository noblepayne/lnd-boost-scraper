(ns boost-scraper.web
  (:require [aleph.http :as http]
            [babashka.http-client :as httpc]
            [boost-scraper.price-feed :as price-feed]
            [boost-scraper.reports :as reports]
            [boost-scraper.shows :as shows]
            [boost-scraper.client-state :as client-state]
            [boost-scraper.analysis :as analysis]
            [boost-scraper.boosties :as boosties]
            [boost-scraper.campaigns :as campaigns]
            [boost-scraper.contributions :as contributions]
            [boost-scraper.schema :as db-schema]
            [boost-scraper.feed :as feed]
            [boost-scraper.query-proxy :as qp]
            [boost-scraper.reconcile :as rec]
            [boost-scraper.ws :as ws]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.math :as math]
            [clojure.string :as str]
            [cybermonday.core :as markdown]
            [datalevin.core :as d]
            [dev.onionpancakes.chassis.core :as html]
            [manifold.deferred :as mf]
            [muuntaja.core :as m]
            [reitit.ring :as ring]
            [reitit.ring.middleware.parameters]
            [reitit.ring.middleware.muuntaja :as muuntaja])
  (:import (java.time Instant ZoneId)
           (java.time.format DateTimeFormatter)))

;; Routes

(defn- safe-regex-for
  "Create regex from show param with validation. Prefers allowlisted show slug, falls back to raw pattern
   with length and ReDoS guard. Returns nil on invalid."
  [show]
  (when (and show (seq show) (< (count show) 200))
    (try
      (let [pattern (or (shows/regex-for show) show)]
        (when (and pattern (< (count pattern) 200))
          (re-pattern pattern)))
      (catch Exception _ nil))))

(defn- validate-before-id
  "Validate before_id length (≤256) to prevent DoS via large string."
  [s]
  (when (and s (seq s) (<= (count s) 256)) s))

(defn two-weeks-ago []
  (let [now (/ (System/currentTimeMillis) 1000)
        two-weeks-ago (- now (* 2 60 60 24 7))]
    (math/round two-weeks-ago)))

;; CSS
(def pico-classless
  (str "\n"
       (str/trim
        (slurp
         (io/resource "pico.classless.min.css")))
       "\n"))

(def js
  (str "\n"
       (str/trim
        (slurp (io/resource "boost_report.js")))
       "\n"))

;; Feed page resources
(def feed-css
  (str "\n"
       (str/trim
        (slurp (io/resource "feed.css")))
       "\n"))

(def feed-js
  (str "\n"
       (str/trim
        (slurp (io/resource "feed.js")))
       "\n"))

(defn format-csv-time
  "Format epoch seconds as YYYY-MM-DD HH:MM:SS."
  [epoch]
  (-> (Instant/ofEpochSecond epoch)
      (.atZone (ZoneId/of "UTC"))
      (.format (DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss"))))

(defn csv-quote
  "Quote and escape a value for CSV. Always wraps in double quotes.
   Doubles any existing double quotes, and prefixes with single quote
   to prevent Excel formula injection."
  [value]
  (let [s (str value)
        escaped (str/replace s "\"" "\"\"")]
    (str "\"" escaped "\"")))

(defn get-boosts [db-conn]
  (fn [request]
    (let [{{:strs [show since json include-unknown client]} :params} request
          default-since (two-weeks-ago)
          json-mode (= json "true")
          include-unknown (not= include-unknown "false")
          show-regex (shows/regex-for show include-unknown)
          client-id (when (and client (seq client) (< (count client) 256)) client)
          show-slug (when show-regex (or (some-> show shows/resolve-show :slug) show))
          resolved-since (cond
                           (and since (re-matches #"^\d+$" since)) (Integer/parseInt since)
                           (and client-id show-slug)
                           (some-> (client-state/get-client-state db-conn client-id show-slug)
                                   :client-state/last-seen-tx)
                           :else default-since)]
      (cond
        (and json-mode show show-regex resolved-since)
        (let [show-pattern (re-pattern show-regex)
              data (-> (reports/get-boost-summary-for-report db-conn show-pattern resolved-since)
                       reports/sort-report
                       reports/normalize-report)]
          (when client-id
            (let [new-hwm (some-> data :summary :last_seen_id)]
              (if (and new-hwm (not= new-hwm resolved-since))
                (client-state/update-last-seen! db-conn client-id show-slug new-hwm)
                (client-state/touch-accessed! db-conn client-id show-slug))))
          {:status 200
           :headers {"content-type" "application/json"}
           :body (json/generate-string data)})

        (and show (not show-regex))
        {:status 400
         :headers {"content-type" "application/json"}
         :body (json/generate-string {:error (str "Invalid show: " show)})}

        :else
        {:status 200
         :headers {"content-type" "text/html; charset=utf-8"}
         :body
         (html/html
          [html/doctype-html5
           [:html
            [:head
             [:meta {:charset "utf-8"}]
             [:meta {:name "viewport", :content "width=device-width, initial-scale=1"}]
             [:meta {:name "color-scheme", :content "light dark"}]
             [:meta {:http-equiv "refresh", :content "60"}]
             [:title "Boosts!"]
             [:style (html/raw pico-classless)]
             [:style (html/raw "div#report blockquote {padding-bottom: 0px;
                                                           padding-top: 0px;}")]
             [:script {:type "text/javascript"}
              (html/raw js)]
             [:body
              [:main
               [:div
                [:h1 [:a {:href "/boosts" :style {:color "inherit" :text-decoration-color "inherit"}} "Boost Report"]]
                (if (not (and show since))
                  ;; Query form
                  [:form {:action "/boosts"}
                   [:label {:for "showselect"} "Show:"]
                   [:select#showselect {:name "show"}
                    (for [show-option (shows/show-options include-unknown)]
                      [:option {:value (:slug show-option)
                                :selected (= (some-> show str/lower-case) (:slug show-option))} (:name show-option)])]
                   [:label {:for "include-unknown"}
                    [:input#include-unknown {:name "include-unknown" :type "checkbox" :checked include-unknown}]
                    " Include Unknown:"]
                   [:label {:for "since"} " Last Seen Timestamp:"]
                   [:input#since {:name "since" :type "text" :value default-since}]
                   [:input {:type "submit" :value "Get Boosts!"}]]
                  ;; Query results
                  (let [show-pattern (re-pattern show-regex)
                        since resolved-since
                        report (reports/boost-report db-conn show-pattern since
                                                     :fiat-sats-rate (price-feed/fiat-sats-rate))]
                    [:div#boosts {:style {:margin-top "10px" :margin-bottom "10px"}}
                     [:div {:style {"padding" "10px"}}
                      [:button#copyMarkdown {:onClick "copyMarkdown()"} "Copy Markdown"]
                      [:button#downloadMarkdown {:onClick "downloadMarkdown()" :style {:display "inline" :margin-left "10px"}} "Download Markdown"]]
                     [:textarea#markdown {:style {:display "none" :position "absolute" :left "-1000px" :top "-1000px"}} report]
                     [:div#report {:style {:margin-top "10px"
                                           :margin-bottom "10px"
                                           :margin-left "50px"
                                           :margin-right "50px"}}
                      (markdown/parse-body report)]]))]]]]]])}))))

(declare handle-reconcile-preview handle-reconcile-backfill handle-reconcile-resolve
         handle-campaigns-list handle-campaign-detail)

(defn routes [db-conn]
  [["/ping"
    {:get {:handler (fn [_] {:status 200 :body "pong\n"})}}]
   ["/ws/boosts"
    {:get {:handler ws/ws-handler}}]
   ["/api/v1/shows"
    {:get {:handler (fn [request]
                      (let [include-unknown-param (get-in request [:params "include-unknown"])
                            include-unknown (or (= include-unknown-param "true") (nil? include-unknown-param))]
                        {:status 200
                         :headers {"content-type" "application/json"}
                         :body (json/generate-string {:shows (shows/show-options include-unknown)})}))}}]
   ["/api/v1/client-states"
    {:get {:handler (fn [_]
                      {:status 200
                       :headers {"content-type" "application/json"}
                       :body (json/generate-string
                              {:client-states
                               (for [state (client-state/list-client-states db-conn)]
                                 {:client (:client-state/client-id state)
                                  :show (:client-state/show-slug state)
                                  :last-seen-tx (:client-state/last-seen-tx state)
                                  :last-accessed-tx (:client-state/last-accessed-tx state)})})})}
     :delete {:handler (fn [{params :params}]
                         (let [client (get params "client")
                               show (get params "show")]
                           (if (and client show)
                             (do
                               (client-state/delete-client-state! db-conn client show)
                               {:status 200
                                :headers {"content-type" "application/json"}
                                :body (json/generate-string {:deleted true})})
                             {:status 400
                              :headers {"content-type" "application/json"}
                              :body (json/generate-string {:error "client and show params required"})})))}}]
   ["/api/v1/client-states/cleanup"
    {:post {:handler (fn [_]
                       (let [deleted (client-state/cleanup-old-states! db-conn 90)]
                         {:status 200
                          :headers {"content-type" "application/json"}
                          :body (json/generate-string {:deleted deleted})}))}}]
   ;; Campaigns — read-only meter surface. The list is an index (slug, title,
   ;; state); pricing lives on the detail route, which can refuse a rate.
   ["/api/v1/campaigns"
    {:get {:handler (handle-campaigns-list db-conn)}}]
   ["/api/v1/campaigns/:slug"
    {:get {:handler (handle-campaign-detail db-conn)}}]
   ;; Web-boost orphan reconcile (Phase 3): preview is read-only; backfill is
   ;; write-gated by WEB_BOOST_RECONCILE_WRITE and answers 403 otherwise.
   ["/api/v1/reconcile/preview"
    {:get {:handler (handle-reconcile-preview db-conn)}}]
   ["/api/v1/reconcile/backfill"
    {:post {:handler (handle-reconcile-backfill db-conn)}}]
   ["/api/v1/reconcile/resolve"
    {:post {:handler (handle-reconcile-resolve db-conn)}}]
   ;; Database self-description — lets a caller (human or bot) write correct
   ;; Datalog without reading source. Includes undeclared attributes.
   ["/api/v1/schema"
    {:get {:handler (fn [request]
                      (let [{{:strs [q examples counts]} :params} request]
                        (try
                          {:status 200
                           :headers {"content-type" "application/json"}
                           :body (json/generate-string (db-schema/cached db-conn {:q q :examples? (= examples "true") :counts? (= counts "true")}))}
                          (catch Exception e
                            {:status 500
                             :headers {"content-type" "application/json"}
                             :body (json/generate-string {:error (.getMessage e)})}))))}}]
   ;; Boosties — booster leaderboards for the periodic segment.
   ;; Fresh numbers are one curl away; no REPL needed.
   ["/api/v1/boosties"
    {:get {:handler (fn [request]
                      (let [{{:strs [show since until limit include-self]} :params} request
                            show (or show "lup")
                            show-regex (safe-regex-for show)
                            since (when since (try (Long/parseLong since) (catch NumberFormatException _ nil)))
                            ;; `until` freezes the window so a published sheet can
                            ;; be reproduced exactly after the show has moved on.
                            until (when until (try (Long/parseLong until) (catch NumberFormatException _ nil)))
                            limit (when limit (try (Long/parseLong limit) (catch NumberFormatException _ nil)))
                            include-self? (= include-self "true")]
                        (if-not show-regex
                          {:status 400
                           :headers {"content-type" "application/json"}
                           :body (json/generate-string {:error (str "Invalid show: " show)})}
                          (try
                            (let [result (boosties/cached-payload db-conn
                                                           (cond-> {:regex show-regex
                                                                    :include-self? include-self?}
                                                             since (assoc :since-epoch since)
                                                             until (assoc :until-epoch until)
                                                             limit (assoc :limit limit)))]
                              {:status 200
                               :headers {"content-type" "application/json"}
                               :body (json/generate-string result)})
                            (catch Exception e
                              {:status 500
                               :headers {"content-type" "application/json"}
                               :body (json/generate-string {:error (.getMessage e)})})))))}}]
   ;; Analysis endpoints
   ["/api/v1/analysis/top-boosters"
    {:get {:handler (fn [request]
                      (let [{{:strs [show start end limit type]} :params} request
                            show-regex (when show (safe-regex-for show))
                            start (when start (Long/parseLong start))
                            end (when end (Long/parseLong end))
                            limit (when limit (Integer/parseInt limit))
                            boost-type (when type (keyword type))]
                        (if-not show-regex
                          {:status 400
                           :headers {"content-type" "application/json"}
                           :body (json/generate-string {:error (str "Invalid show: " show)})}
                          (try
                            (let [results (analysis/top-boosters db-conn show-regex start end limit boost-type)]
                              {:status 200
                               :headers {"content-type" "application/json"}
                               :body (json/generate-string {:boosters results})})
                            (catch Exception e
                              {:status 500
                               :headers {"content-type" "application/json"}
                               :body (json/generate-string {:error (.getMessage e)})})))))}}]
   ["/api/v1/analysis/monday-summary"
    {:get {:handler (fn [request]
                      (let [{{:strs [show type]} :params} request
                            show-regex (when show (safe-regex-for show))
                            boost-type (when type (keyword type))]
                        (if-not show-regex
                          {:status 400
                           :headers {"content-type" "application/json"}
                           :body (json/generate-string {:error (str "Invalid show: " show)})}
                          (try
                            (let [results (analysis/monday-boost-summary db-conn show-regex boost-type)]
                              {:status 200
                               :headers {"content-type" "application/json"}
                               :body (json/generate-string results)})
                            (catch Exception e
                              {:status 500
                               :headers {"content-type" "application/json"}
                               :body (json/generate-string {:error (.getMessage e)})})))))}}]
   ["/api/v1/analysis/monthly-leaderboard"
    {:get {:handler (fn [request]
                      (let [{{:strs [show type]} :params} request
                            show-regex (when show (safe-regex-for show))
                            boost-type (when type (keyword type))]
                        (if-not show-regex
                          {:status 400
                           :headers {"content-type" "application/json"}
                           :body (json/generate-string {:error (str "Invalid show: " show)})}
                          (try
                            (let [results (analysis/top-booster-per-month db-conn show-regex boost-type)]
                              {:status 200
                               :headers {"content-type" "application/json"}
                               :body (json/generate-string results)})
                            (catch Exception e
                              {:status 500
                               :headers {"content-type" "application/json"}
                               :body (json/generate-string {:error (.getMessage e)})})))))}}]
   ["/api/v1/analysis/app-percentages"
    {:get {:handler (fn [_]
                      (try
                        (let [results (analysis/app-percentages db-conn)]
                          {:status 200
                           :headers {"content-type" "application/json"}
                           :body (json/generate-string {:apps results})})
                        (catch Exception e
                          {:status 500
                           :headers {"content-type" "application/json"}
                           :body (json/generate-string {:error (.getMessage e)})})))}}]
   ;; Query proxy endpoint
   ["/api/v1/query"
    {:post {:handler (fn [request]
                       (let [body (:body-params request)
                             query-str (:query body)
                             params (:params body)
                             timeout (:timeout body)
                             limit (:limit body)]
                         (if-not query-str
                           {:status 400
                            :headers {"content-type" "application/json"}
                            :body (json/generate-string {:error "Missing required field: query"})}
                           (let [result (qp/execute-query db-conn query-str
                                                          (cond-> {}
                                                            params (assoc :params params)
                                                            timeout (assoc :timeout timeout)
                                                            limit (assoc :limit limit)))]
                             {:status (cond
                                         (= :ok (:status result)) 200
                                         (= :busy (:code result)) 429
                                         :else 400)
                              :headers {"content-type" "application/json"}
                              :body (json/generate-string result)}))))}}]
   ;; Feed API endpoint — with podcast filter
   ["/api/v1/feed"
    {:get {:handler (fn [request]
                      (let [{{:strs [show podcast since before_time before_index before_id limit]} :params} request
                            show-regex (when show (some-> (shows/regex-for show true) re-pattern))
                            podcast (when (and podcast (seq podcast)) podcast)
                            since (when since (try (Long/parseLong since) (catch NumberFormatException _ nil)))
                            before-time (when before_time (try (Long/parseLong before_time) (catch NumberFormatException _ nil)))
                            before-id (validate-before-id before_id)
                            before-index (when before_index (try (Long/parseLong before_index) (catch NumberFormatException _ nil)))
                            cursor (or before-id before-index)
                            limit (when limit (try (Integer/parseInt limit) (catch NumberFormatException _ nil)))]
                        ;; Observability: log cursor type for feed pagination
                        (when show-regex
                          (println "feed request" {:show show :podcast podcast :since since :before-time before-time :before-id before-id :before-index before-index :cursor cursor :limit limit}))
                        (if-not show-regex
                          {:status 400
                           :headers {"content-type" "application/json"}
                           :body (json/generate-string {:error (str "Invalid show: " show)})}
                          (if (and before_id (seq before_id) (nil? before-id))
                            {:status 400
                             :headers {"content-type" "application/json"}
                             :body (json/generate-string {:error "before_id too long (max 256)"})}
                            (try
                              (let [boosts (feed/get-boosts-for-feed-v2 db-conn show-regex podcast since before-time cursor limit)]
                                {:status 200
                                 :headers {"content-type" "application/json"
                                           "cache-control" "no-cache, no-store, must-revalidate"}
                                 :body (json/generate-string boosts)})
                              (catch Exception e
                                {:status 500
                                 :headers {"content-type" "application/json"}
                                 :body (json/generate-string {:error (.getMessage e)})}))))))}}]
   ;; Podcast list endpoint
   ["/api/v1/feed/podcasts"
    {:get {:handler (fn [request]
                      (let [{{:strs [show]} :params} request
                            show-regex (when show (some-> (shows/regex-for show true) re-pattern))]
                        (if-not show-regex
                          {:status 400
                           :headers {"content-type" "application/json"}
                           :body (json/generate-string {:error (str "Invalid show: " show)})}
                          (try
                            (let [podcasts (feed/get-podcasts-for-feed db-conn show-regex)]
                              {:status 200
                               :headers {"content-type" "application/json"}
                               :body (json/generate-string {:podcasts podcasts})})
                            (catch Exception e
                              {:status 500
                               :headers {"content-type" "application/json"}
                               :body (json/generate-string {:error (.getMessage e)})})))))}}]
   ;; CSV export endpoint
   ["/feed.csv"
    {:get {:handler (fn [request]
                      (let [{{:strs [show podcast since end]} :params} request
                            show-regex (when show (some-> (shows/regex-for show true) re-pattern))
                            podcast (when (and podcast (seq podcast)) podcast)
                            since (when since (try (Long/parseLong since) (catch NumberFormatException _ nil)))
                            end (when end (try (Long/parseLong end) (catch NumberFormatException _ nil)))]
                        (if-not show-regex
                          {:status 400
                           :headers {"content-type" "text/csv"}
                           :body "Invalid show parameter"}
                          (try
                            (let [boosts (feed/get-boosts-for-csv db-conn show-regex podcast since end)
                                  csv-header "time,sender,sats,app,podcast,episode,message\n"
                                  csv-rows (str/join
                                            (map (fn [b]
                                                   (str (csv-quote (format-csv-time (:time b)))
                                                        "," (csv-quote (:sender b))
                                                        "," (csv-quote (:sats b))
                                                        "," (csv-quote (:app b))
                                                        "," (csv-quote (:podcast b))
                                                        "," (csv-quote (:episode b))
                                                        "," (csv-quote (:message b)) "\n"))
                                                 boosts))
                                  csv-content (str csv-header csv-rows)]
                              {:status 200
                               :headers {"content-type" "text/csv"
                                         "content-disposition" (str "attachment; filename=\"boosts-" show ".csv\"")}
                               :body csv-content})
                            (catch Exception e
                              {:status 500
                               :headers {"content-type" "text/csv"}
                               :body (str "Error: " (.getMessage e))})))))}}]
   ["/boosts" {:get {:handler (get-boosts db-conn)}}]
   ;; Feed HTML page
   ["/feed" {:get {:handler (fn [request]
                              (let [{{:strs [show]} :params} request
                                    include-unknown true]
                                (try
                                  {:status 200
                                   :headers {"content-type" "text/html; charset=utf-8"}
                                   :body
                                   (html/html
                                    [html/doctype-html5
                                     [:html
                                      [:head
                                       [:meta {:charset "utf-8"}]
                                       [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
                                       [:meta {:name "color-scheme" :content "dark"}]
                                       [:title "Boost Feed"]
                                       [:style (html/raw feed-css)]]
                                      [:body
                                       [:div.feed-header
                                        [:h1 [:a {:href "/feed"} "Boost Feed"]]
                                        [:ul.nav-tabs
                                         [:li [:a {:href "/boosts"} "Report"]]
                                         [:li [:a.active {:href "/feed"} "Feed"]]]]
                                       [:form.feed-filters {:id "feed-filters"}
                                        [:label {:for "filter-show"} "Show:"]
                                        [:select#filter-show {:name "show"}
                                         (for [show-option (shows/show-options include-unknown)]
                                           [:option {:value (:slug show-option)
                                                     :selected (= (some-> show str/lower-case) (:slug show-option))} (:name show-option)])]
                                        [:label {:for "filter-podcast"} "Podcast:"]
                                        [:select#filter-podcast {:name "podcast"}
                                         [:option {:value ""} "All Podcasts"]]
                                        [:label {:for "filter-since"} "Since:"]
                                        [:input#filter-since {:name "since" :type "number" :placeholder "Epoch timestamp"}]
                                        [:button.btn.btn-primary {:type "submit"} "Filter"]
                                        [:a.btn.btn-outline {:href "/feed"} "Clear"]]
                                       [:div.feed-container {:id "feed-container"}
                                        [:div.feed-empty
                                         [:p "Loading boosts..."]]]
                                       [:div.load-more {:id "load-more" :style {:display "none"}}
                                        [:a {:href "#"} "Load older boosts..."]]
                                       [:div.feed-footer
                                        [:a {:href "https://github.com/Podcastindex-org/helipad" :target "_blank"} "Inspired by Helipad"]]
                                       [:script {:type "text/javascript"} (html/raw feed-js)]]]])}
                                  (catch Exception e
                                    {:status 500
                                     :headers {"content-type" "text/html; charset=utf-8"}
                                     :body (html/html
                                            [html/doctype-html5
                                             [:html
                                              [:head
                                               [:meta {:charset "utf-8"}]
                                               [:title "Error"]]
                                              [:body
                                               [:main
                                                [:h1 "Error"]
                                                [:p (.getMessage e)]]]]])}))))}}]])

(defn http-handler [db-conn]
  (ring/ring-handler
   (ring/router
    (routes db-conn)
    {:data {:muuntaja m/instance
            :middleware [muuntaja/format-middleware
                         reitit.ring.middleware.parameters/parameters-middleware]}})
   (ring/routes (ring/create-default-handler))))

(defn zaprite-api-key
  "Slurp the Zaprite API key from its env-configured path; nil when unset."
  []
  (some-> (System/getenv "ZAPRITE_API_KEY_PATH") not-empty slurp str/trim not-empty))

(defn reconcile-write-enabled?
  "True when WEB_BOOST_RECONCILE_WRITE == \"true\". Read per-request so a
   module/config flip is honored on the next request cycle."
  []
  (= "true" (System/getenv "WEB_BOOST_RECONCILE_WRITE")))

(defn- reconcile-json
  "JSON ring response helper for the reconcile routes."
  [status body]
  {:status status
   :headers {"content-type" "application/json"}
   :body (json/generate-string body)})

(defn handle-reconcile-preview
  "Read-only orphan detection (spec §11 Phase 3): never writes, regardless of
   the write flag. Doubles as the prod dry-run / live-monitoring vehicle."
  [db-conn]
  (fn [_request]
    (if-let [api-key (zaprite-api-key)]
      (try
        (reconcile-json 200
                        (assoc (rec/sync-web-boost-reconcile! db-conn api-key)
                               :write-enabled (reconcile-write-enabled?)))
        (catch Exception e
          (reconcile-json 500 {:error (str "reconcile: " (.getMessage e))})))
      (reconcile-json 400 {:error "ZAPRITE_API_KEY_PATH not set or unreadable"}))))

(defn handle-reconcile-backfill
  "Reconcile write path (spec §11 Phase 3): same detection as preview, then
   transacts the HIGH-confidence orphans. 403 unless WEB_BOOST_RECONCILE_WRITE
   is \"true\"; broadcasts each write like a normal Zaprite boost."
  [db-conn]
  (fn [_request]
    (if-not (reconcile-write-enabled?)
      (reconcile-json 403 {:error "write disabled (WEB_BOOST_RECONCILE_WRITE != true)"})
      (if-let [api-key (zaprite-api-key)]
        (try
          (let [result (rec/sync-web-boost-reconcile!
                        db-conn api-key
                        {:allow-write? true :broadcast-fn ws/broadcast!})]
            (reconcile-json 200
                            (assoc result
                                   :write-enabled true
                                   :skipped (:already-boosted result)
                                   :manual-review (count (:manual-review result))
                                   :unmatched (count (:unmatched result)))))
          (catch Exception e
            (reconcile-json 500 {:error (str "reconcile: " (.getMessage e))})))
        (reconcile-json 400 {:error "ZAPRITE_API_KEY_PATH not set or unreadable"})))))

(defn handle-reconcile-resolve
  "Operator write path for a manual-review invoice (the human pick). Gated by
   the same WEB_BOOST_RECONCILE_WRITE flag as backfill — 403 when off, so a
   resolve is a deliberate two-step (flag on → resolve → flag off). Body:
   {:identifier \"342724\"} with optional :order-id to attribute the boost to
   an order's metadata (message/episode title) instead of a bare invoice
   write. Never called for already-boosted invoices (409)."
  [db-conn]
  (fn [{:keys [body-params]}]
    (if-not (reconcile-write-enabled?)
      (reconcile-json 403 {:error "write disabled (WEB_BOOST_RECONCILE_WRITE != true)"})
      (if-let [api-key (zaprite-api-key)]
        (try
          (let [identifier (or (:identifier body-params)
                               (get body-params "identifier"))
                order-id (or (:order-id body-params) (get body-params "order-id"))]
            (if (empty? identifier)
              (reconcile-json 400 {:error "identifier required"})
              (let [order (when (seq order-id)
                            (first (filter #(= order-id (:id %))
                                           (rec/fetch-unified-orders api-key))))
                    result (rec/resolve-manual-review! db-conn identifier order)]
                (case (:status result)
                  :ok (do (ws/broadcast! (:entity result))
                          (reconcile-json 200
                                          (assoc result
                                                 :write-enabled true
                                                 :identifier identifier)))
                  :already-boosted (reconcile-json 409 result)
                  :not-found (reconcile-json 404 result)))))
          (catch Exception e
            (reconcile-json 500 {:error (str "resolve: " (.getMessage e))})))
        (reconcile-json 400 {:error "ZAPRITE_API_KEY_PATH not set or unreadable"})))))

;; ---------------------------------------------------------------------------
;; Campaigns — read-only internal surface over `campaigns/progress`.
;;
;; The list carries NO money: it is an index, and it has no rate dependency.
;; The detail route is the one that prices a campaign, and pricing can refuse.
;; ---------------------------------------------------------------------------

(defn epoch-now
  "Request-time clock in epoch seconds. A var so route tests can freeze it."
  []
  (quot (System/currentTimeMillis) 1000))

(defn campaign-state
  "Where a campaign is relative to `now`, from its window alone.

   Windows are inclusive of `:opens` and exclusive of `:closes` (campaigns.edn),
   so at the closing second a campaign is already :closed."
  [campaign now]
  (let [{:keys [opens closes]} (:campaign/window campaign)
        now (long now)]
    (cond
      (< now (long opens)) :scheduled
      (>= now (long closes)) :closed
      :else :active)))

(defn- campaigns-list-body
  "slug + title + state, nothing else. A list must never imply a total."
  [now]
  {:campaigns (mapv (fn [c] {:slug (:campaign/slug c)
                             :title (:campaign/title c)
                             :state (campaign-state c now)})
                    (campaigns/campaigns))})

(defn- campaign-detail-body
  "The published contract plus `recent`. No rate ⇒ no payload at all.

   `recent` comes from `campaigns/recent` — the single home for that projection,
   shared with the publisher, so the list can never disagree with `raised`."
  [conn campaign now]
  (let [p (campaigns/progress conn campaign now)]
    (case (:status p)
      :not-found {:status :not-found}
      :no-rate {:status :no-rate}
      {:status :ok
       :body (assoc p :recent (campaigns/recent conn campaign (:rate p)))})))

(defn handle-campaigns-list
  "GET /api/v1/campaigns — index only: slug, title, state. Read-only."
  [_db-conn]
  (fn [_request]
    (reconcile-json 200 (campaigns-list-body (epoch-now)))))

(defn handle-campaign-detail
  "GET /api/v1/campaigns/:slug — the published contract plus `recent`.

   404 unknown slug; 503 when the price feed has neither a fresh nor a stale
   rate. The 503 body carries no numbers: a meter with an invented rate is worse
   than no meter."
  [db-conn]
  (fn [request]
    (let [slug (get-in request [:path-params :slug])
          campaign (campaigns/find-campaign slug)]
      (if-not campaign
        (reconcile-json 404 {:error (str "unknown campaign: " slug)})
        (let [{:keys [status body]}
              (campaign-detail-body db-conn campaign (epoch-now))]
          (case status
            :ok (reconcile-json 200 body)
            :no-rate (reconcile-json 503
                                     {:error (str "BTC/USD rate unavailable; "
                                                  "refusing to publish a meter "
                                                  "with an invented rate")
                                      :status "no-rate"})
            (reconcile-json 404 {:error (str "unknown campaign: " slug)})))))))

(defn make-virtual
  "Like utils/make-virtual but returns a Manifold deferred instead
   of a CompletableFuture."
  [f]
  (fn [& args]
    (let [deferred (mf/deferred)]
      (Thread/startVirtualThread
       (fn []
         (try
           (mf/success! deferred (apply f args))
           (catch Exception e (mf/error! deferred e)))))
      deferred)))

(defn serve
  [db-conn]
  (http/start-server
   (make-virtual (http-handler db-conn))
   {:port (Integer/parseInt (or (System/getenv "SCRAPER_UIPORT") "3223"))
    ;; When other than :none our handler is run on a thread pool.
    ;; As we are wrapping our handler in a new virtual thread per request
    ;; on our own, we have no risk of blocking the (aleph) handler thread and
    ;; don't need an additional threadpool onto which to offload.
    :executor :none}))

(comment
  (require '[boost-scraper.core])
  (def http-handler' (make-virtual (http-handler boost-scraper.core/nodecan-conn)))
  ;; `#'` allows reloading by redef-ing http-handler'
  (def server (http/start-server #'http-handler' {:port 9999 :executor :none}))
  (.close server)
  (-> "http://localhost:9999/ping" httpc/get :body print))
