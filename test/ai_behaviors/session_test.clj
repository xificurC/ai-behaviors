(ns ai-behaviors.session-test
  (:require [ai-behaviors.core :as core]
            [ai-behaviors.session :as session]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private repo-dir
  (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))

(defn- write-behavior! [root name files]
  (let [dir (fs/path root name)]
    (fs/create-dirs dir)
    (doseq [[filename contents] files]
      (spit (fs/file dir filename) contents))))

(defn- with-behaviors
  "Calls `f` with a context over a fresh behavior root holding a mode, a
  modifier and a composite of both, and a fresh state dir."
  [f]
  (let [tmp (fs/create-temp-dir)
        root (str (fs/path tmp "behaviors"))
        state-dir (str (fs/path tmp "state"))]
    (try
      (write-behavior! root "=plan" {"prompt.md" "# #=plan — Plan\nplan :: x -- HARD CONSTRAINT\nPlan things."})
      (write-behavior! root "terse" {"prompt.md" "# #terse — Terse\nterse :: y -- HARD CONSTRAINT"})
      (write-behavior! root "Plan" {"compose" "#=plan #terse"})
      (f {:roots [root]} state-dir)
      (finally (fs/delete-tree tmp)))))

(defn- turn [ctx state-dir session prompt]
  (session/turn! ctx state-dir {:prompt prompt :session_id session}))

(deftest sticky-test
  (with-behaviors
    (fn [ctx state-dir]
      (testing "a prompt with hashtags injects the full block and stores the leaves"
        (let [{:keys [inject active]} (turn ctx state-dir "s1" "go #Plan")]
          (is (= (session/mark-injection (core/injection-context ctx (core/expand-tags ctx ["#Plan"]))) inject))
          (is (= ["#=plan" "#terse"] active))
          (is (= "#=plan #terse\n" (slurp (fs/file state-dir "s1"))))))
      (testing "a prompt without hashtags gets the reminder of the stored set"
        (is (= (session/mark-injection (core/reminder-context ctx ["#=plan" "#terse"]))
               (:inject (turn ctx state-dir "s1" "carry on")))))
      (testing "another session has nothing stored"
        (is (nil? (:inject (turn ctx state-dir "s2" "carry on")))))
      (testing "new hashtags replace the set"
        (turn ctx state-dir "s1" "#terse")
        (is (= ["#terse"] (session/read-active (fs/path state-dir "s1")))))
      (testing "only unknown hashtags keep the set"
        (let [{:keys [inject active]} (turn ctx state-dir "s1" "#nope")]
          (is (= ["#terse"] active))
          (is (= (session/mark-injection (core/reminder-context ctx ["#terse"])) inject))))
      (testing "no session id: injects, stores nothing"
        (is (some? (:inject (session/turn! ctx state-dir {:prompt "#Plan"}))))
        (is (= #{"s1"} (set (map (comp str fs/file-name) (fs/list-dir state-dir)))))))))

(deftest clear-test
  (with-behaviors
    (fn [ctx state-dir]
      (turn ctx state-dir "s1" "#Plan")
      (testing "#CLEAR with other hashtags is refused and keeps the set"
        (is (= {:refuse session/clear-conflict} (turn ctx state-dir "s1" "#CLEAR #terse")))
        (is (= ["#=plan" "#terse"] (session/read-active (fs/path state-dir "s1")))))
      (testing "#EXPLAIN with #CLEAR is refused too"
        (is (= {:refuse session/clear-conflict} (turn ctx state-dir "s1" "#EXPLAIN #CLEAR"))))
      (testing "#CLEAR alone injects nothing and removes the state"
        (is (= {:inject nil :active []} (turn ctx state-dir "s1" "#CLEAR")))
        (is (not (fs/exists? (fs/path state-dir "s1"))))
        (is (nil? (:inject (turn ctx state-dir "s1" "carry on"))))))))

(deftest explain-test
  (with-behaviors
    (fn [ctx state-dir]
      (testing "#EXPLAIN alone with nothing active is refused"
        (is (= {:refuse session/nothing-to-explain} (turn ctx state-dir "s1" "#EXPLAIN"))))
      (turn ctx state-dir "s1" "#terse")
      (testing "#EXPLAIN with hashtags explains them and leaves the set alone"
        (is (= (session/mark-injection (core/explain-context ctx ["#Plan"])) (:inject (turn ctx state-dir "s1" "#EXPLAIN #Plan"))))
        (is (= ["#terse"] (session/read-active (fs/path state-dir "s1")))))
      (testing "#EXPLAIN alone explains the active set"
        (is (= (session/mark-injection (core/explain-context ctx ["#terse"])) (:inject (turn ctx state-dir "s1" "#EXPLAIN"))))))))

(deftest session-id-test
  (with-behaviors
    (fn [ctx state-dir]
      (doseq [bad ["../escape" "a/b" ".."]]
        (testing (pr-str bad)
          (is (thrown? clojure.lang.ExceptionInfo (turn ctx state-dir bad "#Plan"))))))))

;; --- Command line ---------------------------------------------------------------

(defn- run-main
  "Exit code, stdout and stderr of `-main` fed `request`, in a fresh HOME."
  [state-dir request]
  (let [home (fs/create-temp-dir)]
    (try
      (select-keys (p/shell {:in (if (string? request) request (json/generate-string request))
                             :out :string :err :string :continue true
                             :extra-env {"HOME" (str home)
                                         "XDG_CONFIG_HOME" (str (fs/path home ".config"))}}
                            "bb" "-cp" (str (fs/path repo-dir "src")) "-m" "ai-behaviors.session" state-dir)
                   [:exit :out :err])
      (finally (fs/delete-tree home)))))

(deftest main-test
  (let [state-dir (str (fs/create-temp-dir))
        req (fn [prompt] {:prompt prompt :session_id "m1" :cwd repo-dir})]
    (try
      (testing "exit 0, stdout is the injection"
        (let [{:keys [exit out]} (run-main state-dir (req "#Frame"))]
          (is (zero? exit))
          (is (str/starts-with? out "<ai-behaviors>\n<operating-mode>"))))
      (testing "exit 0, stdout is the reminder on a plain prompt"
        (let [{:keys [exit out]} (run-main state-dir (req "carry on"))]
          (is (zero? exit))
          (is (str/starts-with? out "<ai-behaviors>\nActive: #=frame"))))
      (testing "exit 1, one-line reason on stderr"
        (let [{:keys [exit out err]} (run-main state-dir (req "#CLEAR #Code"))]
          (is (= 1 exit))
          (is (= "" out))
          (is (= (str session/clear-conflict "\n") err))))
      (testing "exit 0, empty stdout when there is nothing to inject"
        (run-main state-dir (req "#CLEAR"))
        (is (= {:exit 0 :out "" :err ""} (run-main state-dir (req "carry on")))))
      (testing "bad input is refused"
        (is (= 1 (:exit (run-main state-dir "not json"))))
        (is (= 1 (:exit (run-main state-dir "[1]"))))
        (is (= 1 (:exit (run-main state-dir {:prompt "#Frame" :session_id "../x"})))))
      (finally (fs/delete-tree state-dir)))))

;; --- Edge cases ----------------------------------------------------------------

(deftest edge-respond-test
  (with-behaviors
    (fn [ctx state-dir]
      (write-behavior! (first (:roots ctx)) "Loop" {"compose" "#Loop"})
      (testing "absent prompt is an empty prompt"
        (is (= {:inject nil :active []} (session/turn! ctx state-dir {:session_id "e1"}))))
      (testing "#CLEAR repeated is still #CLEAR alone"
        (turn ctx state-dir "e1" "#Plan")
        (is (= {:inject nil :active []} (turn ctx state-dir "e1" "#CLEAR #CLEAR"))))
      (testing "#CLEAR with an unknown hashtag is a conflict, as in the hook"
        (is (= {:refuse session/clear-conflict} (turn ctx state-dir "e1" "#CLEAR #nope"))))
      (testing "#EXPLAIN with only unknown hashtags injects nothing, keeps the set"
        (turn ctx state-dir "e1" "#terse")
        (is (= {:inject nil :active ["#terse"]} (turn ctx state-dir "e1" "#EXPLAIN #nope"))))
      (testing "a cycle in the prompt is refused, not thrown"
        (is (contains? (turn ctx state-dir "e1" "#Loop") :refuse)))
      (testing "a cycle reached from stored state is refused, not thrown"
        (spit (fs/file state-dir "e2") "#Loop\n")
        (is (contains? (turn ctx state-dir "e2" "carry on") :refuse)))
      (testing "a stored tag whose behavior was deleted"
        (spit (fs/file state-dir "e3") "#gone #terse\n")
        (is (str/starts-with? (:inject (turn ctx state-dir "e3" "carry on")) "<ai-behaviors>\nActive: #gone #terse")))
      (testing "an empty state file is no state"
        (spit (fs/file state-dir "e4") "")
        (is (nil? (:inject (turn ctx state-dir "e4" "carry on")))))
      (testing "CRLF state file"
        (spit (fs/file state-dir "e5") "#terse\r\n")
        (is (= ["#terse"] (session/read-active (fs/path state-dir "e5")))))
      (testing "hashtag after CR, tab, start of a later line"
        (is (= ["#terse"] (:active (turn ctx state-dir "e6" "x\r#terse"))))
        (is (= ["#terse"] (:active (turn ctx state-dir "e7" "x\t#terse"))))
        (is (= ["#terse"] (:active (turn ctx state-dir "e8" "x\n#terse")))))
      (testing "hashtag glued to punctuation does not count"
        (is (= [] (:active (turn ctx state-dir "e9" "(#terse) \"#terse\""))))))))

(deftest edge-main-test
  (let [state-dir (str (fs/create-temp-dir))
        one-line? (fn [{:keys [exit err]}]
                    (and (= 1 exit) (= 1 (count (str/split-lines err))) (not (str/includes? err "Error -----"))))]
    (try
      (testing "prompt of the wrong type: exit 1, one-line reason"
        (is (one-line? (run-main state-dir {:prompt 42 :session_id "x"}))))
      (testing "session_id of the wrong type: exit 1, one-line reason"
        (is (one-line? (run-main state-dir {:prompt "#Frame" :session_id 42}))))
      (testing "session_id too long for a file name: exit 1, one-line reason"
        (is (one-line? (run-main state-dir {:prompt "#Frame" :session_id (apply str (repeat 300 "a"))}))))
      (testing "state dir is a file: exit 1, one-line reason"
        (let [f (str (fs/create-temp-file))]
          (try (is (one-line? (run-main f {:prompt "#Frame" :session_id "x"})))
               (finally (fs/delete f)))))
      (testing "empty stdin: exit 1, one-line reason"
        (is (one-line? (run-main state-dir ""))))
      (testing "no state dir argument: exit 1, one-line reason"
        (is (one-line? (select-keys (p/shell {:in "{}" :out :string :err :string :continue true}
                                             "bb" "-cp" (str (fs/path repo-dir "src")) "-m" "ai-behaviors.session")
                                    [:exit :err]))))
      (finally (fs/delete-tree state-dir)))))

(deftest stored-set-parity-test
  (doseq [prompt ["#Spike" "#Spike #=research" "#Code #proceed" "#deep" "#Spike #nonexistent" "#Collate #Spike"]]
    (testing (pr-str prompt)
      (let [home (fs/create-temp-dir)
            state-dir (str (fs/create-temp-dir))
            env {"HOME" (str home) "XDG_CONFIG_HOME" (str (fs/path home ".config"))}]
        (try
          (p/shell {:in (json/generate-string {:prompt prompt :session_id "ps" :cwd repo-dir})
                    :out :string :err :string :continue true :extra-env env}
                   "bash" (str (fs/path repo-dir "hooks" "inject-behaviors.sh")))
          (run-main state-dir {:prompt prompt :session_id "ps" :cwd repo-dir})
          (is (= (str/trim (slurp (fs/file home ".claude" "behaviors-state" "ps")))
                 (str/trim (slurp (fs/file state-dir "ps"))))
              "the session stores what the Claude Code hook stores")
          (finally (fs/delete-tree home) (fs/delete-tree state-dir)))))))

(deftest resubmitted-injection-test
  ;; opencode's /undo puts the saved message, injection included, back in the
  ;; input box; a second copy of the plugin sees the first one's injection too.
  (let [home (fs/create-temp-dir)
        ctx (core/context {:repo-dir repo-dir :cwd repo-dir :home (str home)
                           :xdg-config-home (str (fs/path home ".config"))})
        state-dir (str (fs/create-temp-dir))]
    (try
      (let [first-inject (:inject (turn ctx state-dir "r1" "review this #deep"))]
        (turn ctx state-dir "r1" (str first-inject "\n\nreview this #deep"))
        (is (= ["#deep"] (session/read-active (fs/path state-dir "r1")))
            "resubmitting the injected text does not activate hashtags quoted inside it")
        (is (= ["#Frame"] (core/parse-hashtags (session/strip-injections (str first-inject "\n\n#Frame"))))
            "stripping leaves the user's own text"))
      (finally (fs/delete-tree state-dir) (fs/delete-tree home)))))

(deftest request-error-test
  (is (nil? (session/request-error {:prompt "x" :session_id "s" :cwd "/"})))
  (is (nil? (session/request-error {})))
  (is (= "Invalid request: session_id must be a string" (session/request-error {:prompt "x" :session_id 42})))
  (is (= "Invalid request JSON: expected an object" (session/request-error [1]))))

;; --- Injection marker -------------------------------------------------------------

(def ^:private marker-samples
  {:plain                "hi #Frame"
   :one-block            "<ai-behaviors>\nx #Code\n</ai-behaviors>\n\nhi #Frame"
   :two-blocks           "<ai-behaviors>\na #Code\n</ai-behaviors>\n\n<ai-behaviors>\nb #Debug\n</ai-behaviors>\n\nhi"
   :empty-block          "<ai-behaviors>\n\n</ai-behaviors>\nhi"
   :mid-text             "before <ai-behaviors>\n#Code\n</ai-behaviors> after #Frame"
   :crlf                 "<ai-behaviors>\r\nx #Code\r\n</ai-behaviors>\r\n\r\nhi #Frame"
   :unterminated         "<ai-behaviors>\nx #Code\n\nhi #Frame"
   :indented-after       "<ai-behaviors>\nx\n</ai-behaviors>\n\n    indented code"
   :nbsp-after           "<ai-behaviors>\nx\n</ai-behaviors>  hi"
   :glued-tag            "<ai-behaviors>\nx\n</ai-behaviors>#Frame"})

(deftest marker-edge-test
  (testing "every block is removed, the user's text kept"
    (is (= "hi #Frame" (session/strip-injections (:one-block marker-samples))))
    (is (= "hi" (session/strip-injections (:two-blocks marker-samples))))
    (is (= "hi" (session/strip-injections (:empty-block marker-samples))))
    (is (= "before  after #Frame" (session/strip-injections (:mid-text marker-samples)))))
  (testing "a hashtag right after the block counts"
    (is (= ["#Frame"] (core/parse-hashtags (session/strip-injections (:glued-tag marker-samples))))))
  (testing "CRLF line endings are still a block"
    (is (= ["#Frame"] (core/parse-hashtags (session/strip-injections (:crlf marker-samples))))))
  (testing "an unterminated block: its hashtags are the user's"
    (is (= ["#Code" "#Frame"] (core/parse-hashtags (session/strip-injections (:unterminated marker-samples))))))
  (testing "a behavior text quoting the closing tag stays inside its block"
    (let [block (session/mark-injection "doc:\n</ai-behaviors>\n#Code still injected")]
      (is (= "hi" (session/strip-injections (str block "\n\nhi"))))
      (is (str/includes? block "</ai-behaviors >"))))
  (testing "the user's indentation after a block survives"
    (is (= "    indented code" (session/strip-injections (:indented-after marker-samples))))))

(defn- strip-with-node
  "Each of `samples` with every match of `js-regex` (JavaScript source) removed,
  as node computes it."
  [js-regex samples]
  (let [script (str "const re = " js-regex ";"
                    "const s = JSON.parse(require('fs').readFileSync(0, 'utf8'));"
                    "const out = {}; for (const k in s) out[k] = s[k].replace(re, '');"
                    "process.stdout.write(JSON.stringify(out))")]
    (json/parse-string (:out (p/shell {:in (json/generate-string samples) :out :string}
                                      "node" "-e" script))
                       true)))

(deftest marker-agrees-with-plugin-test
  (if-not (fs/which "node")
    (println "skipped: node not on PATH")
    (let [ts (slurp (fs/file repo-dir "opencode" "ai-behaviors.ts"))
          js-regex (second (re-find #"const INJECTION_BLOCK = (/.*/g)" ts))]
      (is (some? js-regex) "found INJECTION_BLOCK in the plugin")
      (when js-regex
        (let [js (strip-with-node js-regex marker-samples)]
          (doseq [[k sample] marker-samples]
            (testing (name k)
              (is (= (session/strip-injections sample) (get js k))))))))))
