#!/usr/bin/env bb
;; BOXP-1503: create --follow-up の行の分け方を Conditions の parser (parse-conditions) と突き合わせる。
;; 仕様: vault Projects/task-board-conditions/spec.md「子票へ写すときの行の分け方」。
;; 見るのは下の行を 4 行まで並べた節だけ。
(ns follow-up-parser-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]))

(def bin (fs/path (fs/parent (fs/canonicalize *file*)) "../../docker/hermes-agent/skills/obsidian-task-board/bin"))
(load-file (str (fs/path bin "task-board.bb")))
(load-file (str (fs/path bin "task_board_todos.bb")))
(def inherited (resolve 'task-board/inherited-constraints))
(def parse (resolve 'task-board-todos/parse-conditions))

(defn copied [lines] (vec (inherited {:body-lines (vec (concat ["## Conditions"] lines ["## Notes"]))})))

(defn words [line] (str/trim (str/replace line #"^\s*(?:[-*]\s+)?(?:\[.?\]\s+)?" "")))

(defn expected
  "What the parser reads as a constraint, less what is written as an approval or a cancellation."
  [lines]
  (vec (for [item (parse (str/join "\n" (concat ["## Conditions"] lines ["## Notes"])))
             :let [w (words (:line item))]
             :when (not (re-find #"^CD-\d+【(?:承認|取消)】" w))
             out (concat (when-not (re-matches #"CD-\d+\s*(?:【[^】]*】)?" w) [w])
                         (map words (remove #(re-find #"^\s*[-*]\s*(?:由来|取消理由|取消者):" %) (:children item))))]
         out)))

(def item-lines
  ["- CD-01【承認】a" "- CD-02【制約】b" "- CD-03【取消】c" "  - CD-05【制約】e" "  - CD-06【承認】f"
   "- [ ] CD-07【承認】g" "  CD-08【承認】h" "- i" "  - j" "k" "- CD-09【制約】" "  - [ ] CD-11 l"])

(defn sequences [alphabet n]
  (mapcat (fn [len] (reduce (fn [acc _] (for [s acc, l alphabet] (conj s l))) [[]] (range len)))
          (range 1 (inc n))))

(defn mismatches [alphabet want]
  (take 5 (for [s (sequences alphabet 4)
                :let [got (copied s), w (want s)]
                :when (not= got w)]
            {:lines s :copied got :expected w})))

(deftest same-split-as-the-parser
  (is (empty? (mismatches (conj item-lines "  - 由来: boxp") expected))))

;; 空行は無いのと同じ。parser は空行で親子が切れるので、空行を抜いた節の読みを正解にする。
(def blank-lines ["" "-" "  -"])

(deftest a-blank-line-changes-nothing
  (is (empty? (mismatches (into ["- CD-01【承認】a" "- CD-02【制約】b" "- CD-03【取消】c" "  - CD-05【制約】e" "- i" "  - j"] blank-lines)
                          #(expected (remove (set blank-lines) %))))))

(let [{:keys [fail error]} (run-tests 'follow-up-parser-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
