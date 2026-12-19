(ns roman-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is run-tests testing]]))

(def ^:private script-dir
  (or (fs/parent *file*) (fs/path ".")))

(load-file (str (fs/path script-dir "roman.bb")))

(def ^:private to-roman
  (let [v (ns-resolve 'roman 'to-roman)]
    (when-not v
      (throw (ex-info "roman/to-roman is not defined" {})))
    @v))

(deftest to-roman-valid-values-test
  (testing "converts integers 1..3999 including subtractive notation"
    (doseq [[input expected] [[1 "I"]
                              [3 "III"]
                              [4 "IV"]
                              [9 "IX"]
                              [14 "XIV"]
                              [40 "XL"]
                              [90 "XC"]
                              [400 "CD"]
                              [944 "CMXLIV"]
                              [1994 "MCMXCIV"]
                              [2026 "MMXXVI"]
                              [3999 "MMMCMXCIX"]]]
      (is (= expected (to-roman input))
          (str "input=" input)))))

(deftest to-roman-invalid-values-test
  (testing "throws ex-info for out-of-range or non-integer values"
    (doseq [bad [0 4000 -1 1.5 "10"]]
      (is (thrown? clojure.lang.ExceptionInfo (to-roman bad))
          (str "bad=" (pr-str bad))))))

(let [{:keys [fail error]} (run-tests 'roman-test)]
  (when (pos? (+ fail error))
    (System/exit 1)))
