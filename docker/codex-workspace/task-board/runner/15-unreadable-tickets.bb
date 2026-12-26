;; BOXP-1434 (spec: Projects/task-board-unreadable-ticket/spec.md in the vault).
;; The tickets on the Board whose files cannot be read: observed once per tick for
;; the log line, the metrics behind the alert (N1-N3), and the hold of new starts
;; when too much is unreadable to trust the vault (U8). The skipping itself is in
;; the loops, on a fresh read (`ticket-problem`).

(def unreadable-metrics-max 20)

(defn unreadable-limit []
  (let [v (parse-long (str/trim (env "CODEX_TASK_BOARD_UNREADABLE_LIMIT" "5")))]
    (if (and v (>= v 0)) v 5)))

(def unreadable-state
  "{:tickets {id reason} :hold? bool} of the last observation."
  (atom {:tickets {} :hold? false}))

(defn- ticket-number [id] (parse-long (subs id 5)))

(defn observe-unreadable-tickets!
  "Reads only. Returns and keeps the state; logs when it changed."
  []
  (let [cards (parse-board-cards (vec (read-lines (board-path))))
        problems (into {} (keep (fn [id] (when-let [reason (ticket-problem id)] [id reason]))) (distinct (map :ticket-id cards)))
        open (count (distinct (for [{:keys [ticket-id status]} cards :when (and (not= "done" status) (problems ticket-id))] ticket-id)))
        hold? (or (> open (unreadable-limit)) (not (fs/directory? (tickets-dir))))
        state {:tickets problems :hold? hold?}
        [before _] (reset-vals! unreadable-state state)]
    (when (not= before state)
      (log! (if (or (seq problems) hold?)
              (str "WARN: unreadable tickets skipped (" (count problems) ", not done " open "): "
                   (str/join ", " (for [id (sort-by ticket-number (keys problems))] (str id "=" (problems id))))
                   (when hold? "; the vault cannot be trusted, starting no new run"))
              "every ticket on the board is readable again")))
    state))

(defn unreadable-metrics-text
  "N1: ticket id and a fixed reason only, at most `unreadable-metrics-max` series."
  []
  (let [{:keys [tickets hold?]} @unreadable-state
        gauge (fn [name help] (str "# HELP " name " " help "\n# TYPE " name " gauge\n"))]
    (str (gauge "codex_task_board_tickets_unreadable" "Tickets on the board whose file cannot be read (skipped).")
         "codex_task_board_tickets_unreadable " (count tickets) "\n"
         (gauge "codex_task_board_ticket_unreadable" "1 per unreadable ticket (at most 20 series).")
         (apply str (for [id (take unreadable-metrics-max (sort-by ticket-number (keys tickets)))]
                      (str "codex_task_board_ticket_unreadable{ticket=\"" id "\",reason=\"" (tickets id) "\"} 1\n")))
         (gauge "codex_task_board_start_hold" "1 while no new run starts because too many tickets are unreadable.")
         "codex_task_board_start_hold " (if hold? 1 0) "\n")))
