(ns roman)

(def ^:private roman-numerals
  [[1000 "M"]
   [900  "CM"]
   [500  "D"]
   [400  "CD"]
   [100  "C"]
   [90   "XC"]
   [50   "L"]
   [40   "XL"]
   [10   "X"]
   [9    "IX"]
   [5    "V"]
   [4    "IV"]
   [1    "I"]])

(defn to-roman
  "1 から 3999 の整数をローマ数字文字列（減算記法）に変換する。
   整数以外または範囲外の値には ex-info を投げる。"
  [n]
  (when-not (integer? n)
    (throw (ex-info "n must be an integer" {:value n})))
  (when (or (< n 1) (> n 3999))
    (throw (ex-info "n must be between 1 and 3999" {:value n})))
  (loop [rem-n n
         [[val sym] & more :as table] roman-numerals
         sb (StringBuilder.)]
    (cond
      (zero? rem-n) (str sb)
      (>= rem-n val) (recur (- rem-n val) table (.append sb sym))
      :else (recur rem-n more sb))))
