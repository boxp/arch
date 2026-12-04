#!/usr/bin/env bb
;; 段 2a: the home apply port (家の盤の適用口).
;; Spec: vault Projects/kohako-home/kanban-board-spec.md, section 段 2a.
;;
;; This file decides and serves only: `reorder` is a pure function of the board
;; lines, `handler` validates, authenticates and keeps the op ledger. The writes
;; themselves are effects passed in by the runner (task_board_runner.bb,
;; home-apply-env), which takes its own locks in the order of move-card!.
;; The port is closed unless both settings exist (see `settings`).
(ns home-apply
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def known-lanes #{"Draft" "Backlog" "Ready" "In Progress" "Waiting" "Blocked" "Done"})
(def max-body-bytes 65536)
(def max-note-chars 4000)

;; ---------------------------------------------------------------------------
;; Board reading (the spec's 「列」: `## name` up to the next `## `, `***` or settings)

(defn card-line? [line] (boolean (re-matches #"\s*-\s+\[[ xX]\]\s.*|\s*-\s+\[[ xX]\]" line)))
(defn ticket-id [line]
  (or (second (re-find #"\[\[Tickets/(BOXP-\d+)\|" line))
      (second (re-find #"\]\(Tickets/(BOXP-\d+)\)" line))))

(defn sections
  "[{:name :start :end}] where lines (start, end) are the body of `## name`."
  [lines]
  (let [n (count lines)
        body-start (if (= "---" (first lines))
                     (or (some (fn [i] (when (= "---" (nth lines i)) (inc i))) (range 1 n)) n)
                     0)]
    (loop [i body-start cur nil acc []]
      (let [close #(if cur (conj acc (assoc cur :end i)) acc)]
        (if (or (>= i n) (str/starts-with? (nth lines i) "%% kanban:settings"))
          (close)
          (let [line (nth lines i)]
            (cond
              (re-matches #"##\s+.*" line)
              (recur (inc i) {:name (str/trim (subs line 2)) :start (inc i)} (close))
              (= "***" (str/trim line)) (recur (inc i) nil (close))
              :else (recur (inc i) cur acc))))))))

(defn- indexes-in [lines {:keys [start end]} target]
  (filterv #(= target (nth lines %)) (range start end)))

(defn reorder
  "Move the card line `line` of lane `lane` before `before` (or after the lane's
  last card when nil). Returns {:result :applied :lines new-lines} or
  {:result :conflict|:held :reason r} (nothing to write)."
  [lines {:keys [lane line before]}]
  (let [lines (vec lines)
        lanes (filterv #(= lane (:name %)) (sections lines))
        sec (when (= 1 (count lanes)) (first lanes))
        idx (when sec (indexes-in lines sec line))
        bidx (when (and sec (some? before)) (indexes-in lines sec before))]
    (cond
      (not sec) {:result :conflict :reason "lane_not_found"}
      (not (card-line? line)) {:result :conflict :reason "not_a_card"}
      (not= 1 (count idx)) {:result :conflict :reason "line_not_found"}
      (= line before) {:result :conflict :reason "before_is_line"}
      (and (some? before) (not= 1 (count bidx))) {:result :conflict :reason "before_not_found"}
      (and (ticket-id line)
           (< 1 (count (for [s (sections lines) :when (not= "Archive" (:name s))
                             i (range (:start s) (:end s))
                             :let [l (nth lines i)]
                             :when (and (card-line? l) (= (ticket-id line) (ticket-id l)))]
                         i))))
      {:result :held :reason "duplicate_cards"}
      :else
      (let [i (first idx)
            without (vec (concat (subvec lines 0 i) (subvec lines (inc i))))
            sec' (update sec :end dec)
            at (if (some? before)
                 (first (indexes-in without sec' before))
                 (if-let [last-card (last (filter #(card-line? (nth without %)) (range (:start sec') (:end sec'))))]
                   (inc last-card)
                   i))]
        {:result :applied
         :lines (vec (concat (subvec without 0 at) [line] (subvec without at)))}))))

;; ---------------------------------------------------------------------------
;; Obsidian Sync conflict copies (`ob` names them `{stem} (Conflicted copy {device} {time}).md`
;; or `{stem} (Conflicted copy).md` next to the file). While one exists the board is not
;; reordered. Notes are still appended (held would leave the text only in the browser).

(defn conflict-copy-name? [file-name other]
  (let [stem (str/replace file-name #"\.md$" "")]
    (boolean (and (str/starts-with? other (str stem " (Conflicted copy"))
                  (re-matches #" \(Conflicted copy( [^)]*)?\)\.md" (subs other (count stem)))))))

(defn conflict-copy? [path]
  (let [f (fs/file-name path)
        dir (fs/parent (fs/absolutize path))]
    (boolean (and dir (fs/directory? dir)
                  (some #(conflict-copy-name? f (fs/file-name %)) (fs/list-dir dir))))))

(def conflict-copy-held {:result :held :reason "conflict_copy"})

;; ---------------------------------------------------------------------------
;; Requests

(defn- rejected [reason] {:result :rejected :reason reason})

(defn note-lines [text]
  (->> (str/split-lines (str/replace (str text) "\r" "")) (remove str/blank?) vec))

(defn validate
  "nil when the request has the right shape, else {:result :rejected :reason r}."
  [{:keys [op_id op lane line before ticket text]}]
  (cond
    (not (and (string? op_id) (re-matches #"[A-Za-z0-9_-]{8,64}" op_id))) (rejected "bad_op_id")
    (= "reorder" op)
    (cond
      (not (contains? known-lanes lane)) (rejected "bad_lane")
      (not (and (string? line) (not (str/blank? line)) (not (str/includes? line "\n")))) (rejected "bad_line")
      (not (or (nil? before) (and (string? before) (not (str/includes? before "\n"))))) (rejected "bad_before"))
    (= "note" op)
    (cond
      (not (and (string? ticket) (re-matches #"BOXP-\d{1,6}" ticket))) (rejected "bad_ticket")
      (not (and (string? text) (<= 1 (count text) max-note-chars) (seq (note-lines text)))) (rejected "bad_text"))
    :else (rejected "bad_op")))

(defn note-text
  "The Notes bullet body (after `- {date}: `): first line, then the rest indented."
  [op-id text]
  (let [[first-line & more] (note-lines text)]
    (str/join "\n" (cons (str "kohako-home op:" op-id " メモ: " first-line) (map #(str "  " %) more)))))

;; ---------------------------------------------------------------------------
;; Ledger: <root>/home-apply/ops.jsonl (no note text)

(defn ledger-lookup [path op-id]
  (when (fs/exists? path)
    (some (fn [l] (let [e (try (json/parse-string l true) (catch Exception _ nil))]
                    (when (= op-id (:op_id e)) e)))
          (str/split-lines (slurp (str path))))))

(defn ledger-append! [path entry]
  (fs/create-dirs (fs/parent (fs/path path)))
  (spit (str path) (str (json/generate-string entry) "\n") :append true))

(def ledger-mutex (Object.))

;; ---------------------------------------------------------------------------
;; HTTP

(defn settings
  "{:port :token} when both settings exist and the token is 16+ chars, else nil (closed)."
  [env]
  (let [port (some-> (get env "CODEX_TASK_BOARD_HOME_APPLY_PORT") str/trim parse-long)
        token (get env "CODEX_TASK_BOARD_HOME_APPLY_TOKEN")]
    (when (and port (< 0 port 65536) (string? token) (<= 16 (count token)))
      {:port port :token token})))

(defn- respond [status m]
  {:status status :headers {"Content-Type" "application/json; charset=utf-8"}
   :body (json/generate-string m)})

(defn- token-ok? [token header]
  (let [expected (.getBytes (str "Bearer " token) "UTF-8")
        given (.getBytes (str header) "UTF-8")]
    (java.security.MessageDigest/isEqual expected given)))

(defn- read-body
  "The body as a string, or ::too-large past max-body-bytes."
  [body]
  (if (nil? body)
    ""
    (let [buf (byte-array (inc max-body-bytes))
          n (loop [off 0]
              (if (> off max-body-bytes) off
                  (let [r (.read ^java.io.InputStream body buf off (- (inc max-body-bytes) off))]
                    (if (neg? r) off (recur (+ off r))))))]
      (if (> n max-body-bytes) ::too-large (String. buf 0 n "UTF-8")))))

(defn- run-op [{:keys [reorder! note!]} {:keys [op lane line before ticket op_id text] :as req}]
  (case op
    "reorder" (reorder! (ticket-id line) (fn [lines] (reorder lines {:lane lane :line line :before before})))
    "note" (note! ticket (note-text op_id text))))

(defn- reply [op-id {:keys [result reason]} replayed?]
  (respond (if (= "rejected" (name result)) 400 200)
           (cond-> {:op_id op-id :result (name result) :replayed replayed?}
             (and reason (not= "applied" (name result))) (assoc :reason reason))))

(defn handler
  "Ring handler. env: {:token :ledger-path :reorder! (fn [ticket-id f]) :note! (fn [ticket text])}.
  reorder! calls f with the current board lines under the runner locks, writes
  :lines when :applied and returns {:result :reason}; note! appends once."
  [{:keys [token ledger-path] :as env}]
  (fn [{:keys [request-method uri headers body]}]
    (cond
      (not= "/apply" uri) (respond 404 {:error "not_found"})
      (not= :post request-method) (respond 405 {:error "method_not_allowed"})
      (not (token-ok? token (get headers "authorization"))) (respond 401 {:error "unauthorized"})
      :else
      (let [raw (read-body body)]
        (if (= ::too-large raw)
          (respond 413 {:error "too_large"})
          (let [req (try (json/parse-string raw true) (catch Exception _ ::bad))]
            (if-not (map? req)
              (respond 400 {:result "rejected" :reason "bad_json" :replayed false})
              (let [op-id (:op_id req)
                    invalid (validate req)]
                (if (and invalid (= "bad_op_id" (:reason invalid)))
                  (reply nil invalid false)
                  (locking ledger-mutex
                    (if-let [prior (ledger-lookup ledger-path op-id)]
                      (reply op-id {:result (:result prior) :reason (:reason prior)} true)
                      (try
                        (let [out (or invalid (run-op env req))]
                          (ledger-append! ledger-path
                                          (cond-> {:op_id op-id :op (:op req) :result (name (:result out))
                                                   :at (str (java.time.Instant/now))}
                                            (:reason out) (assoc :reason (:reason out))
                                            (= "reorder" (:op req)) (assoc :lane (:lane req))
                                            (= "note" (:op req)) (assoc :ticket (:ticket req))))
                          (reply op-id out false))
                        (catch Exception e
                          (binding [*out* *err*] (println "home-apply: write failed for" op-id (.getMessage e)))
                          (respond 500 {:op_id op-id :error "write_failed"}))))))))))))))

(defn start!
  "Start listening on 0.0.0.0:port (reachability is limited by NetworkPolicy).
  Returns the stop fn."
  [{:keys [port]} env]
  (require 'org.httpkit.server)
  ((resolve 'org.httpkit.server/run-server) (handler env) {:port port :ip "0.0.0.0" :max-body (* 1024 1024)}))
