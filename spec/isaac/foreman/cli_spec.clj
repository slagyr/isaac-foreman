(ns isaac.foreman.cli-spec
  (:require
    [clojure.string :as str]
    [isaac.foreman.core :as core]
    [isaac.foreman.cli :as sut]
    [isaac.foundation.fs :as fs]
    [isaac.foundation.nexus :as nexus]
    [speclj.core :refer :all]))

(def lighthouse
  {:initial     :dark
   :actions     {:light-lamp {:type :log :message "lamp lit"}
                 :douse-lamp {:type :log :message "lamp doused"}}
   :transitions [{:start :dark :event :dusk :end :lit :actions [:light-lamp]}
                 {:start :lit :event :dawn :end :dark :actions [:douse-lamp]}]})

(describe "isaac.foreman.cli"

  (with mem (fs/mem-fs))
  (with root "/isaac-state")
  (with now (java.time.Instant/parse "2026-03-01T18:00:00Z"))

  (around [example]
    (nexus/-with-nested-nexus {:fs @mem}
      (fs/mkdirs @mem (str @root "/config"))
      (fs/spit @mem (str @root "/config/isaac.edn")
               (pr-str {:defaults {:frequencies {:crew "main"} :crew {:model "grover"}}
                        :crew {"main" {}} :models {"grover" {:model "echo" :provider :grover :context-window 32768}}
                        :providers {"grover" {}} :machines {"lighthouse-watch" lighthouse}}))
      (example)))

  (it "start then signal then status through the CLI dispatcher"
    (let [opts {:fs @mem :root @root :now @now}
          start-out (with-out-str
                      (should= 0 (sut/run (assoc opts :_raw-args ["start" "lighthouse-watch" "beacon-7"]))))
          sig-out   (with-out-str
                      (should= 0 (sut/run (assoc opts :_raw-args ["signal" "lighthouse-watch" "beacon-7" "dusk"]))))
          st-out    (with-out-str
                      (should= 0 (sut/run (assoc opts :_raw-args ["status" "lighthouse-watch" "beacon-7"]))))]
      (should (str/includes? start-out "beacon-7: dark"))
      (should (str/includes? sig-out "beacon-7: dark -> lit (dusk)"))
      (should (re-find #"beacon-7\s+lit\s+since 2026-03-01T18:00" st-out))))

  (it "watch exits immediately when the instance is already in the until set"
    (let [opts {:fs @mem :root @root :now @now}]
      (with-out-str (sut/run (assoc opts :_raw-args ["start" "lighthouse-watch" "beacon-7"])))
      (let [out (with-out-str
                  (should= 0 (sut/run (assoc opts :_raw-args
                                              ["watch" "lighthouse-watch" "beacon-7" "--until" "dark,lit"]))))]
        (should-contain "beacon-7: dark" out))))

  (it "watch reports an unknown machine and instance"
    (let [opts {:fs @mem :root @root}
          err  (java.io.StringWriter.)]
      (binding [*err* err]
        (should= 1 (sut/run (assoc opts :_raw-args ["watch" "ghost"]))))
      (should-contain "unknown machine: ghost" (str err))
      (binding [*err* err]
        (should= 1 (sut/run (assoc opts :_raw-args ["watch" "lighthouse-watch" "ghost"]))))
      (should-contain "unknown instance: ghost" (str err))))

  (it "signal accepts EDN data and passes it to the machine"
    (let [received (atom nil)]
      (with-redefs [core/signal! (fn [opts] (reset! received opts))]
        (should= 0 (sut/run {:fs @mem :root @root :_raw-args
                             ["signal" "lighthouse-watch" "beacon-7" "dusk" "--data" "{:tide \"high\"}"]})))
      (should= {:tide "high"} (:data @received))))

  (it "signal accepts shell-split EDN data"
    (let [received (atom nil)]
      (with-redefs [core/signal! (fn [opts] (reset! received opts))]
        (should= 0 (sut/run {:fs @mem :root @root :_raw-args
                             ["signal" "lighthouse-watch" "beacon-7" "dusk" "--data" "{:tide" "high" "}"]})))
      (should= {:tide "high"} (:data @received))))

  (it "a one-word --data map leaves following options available"
    (let [out (with-out-str
                (should= 0 (sut/run {:fs @mem :root @root :now @now :_raw-args
                                     ["start" "lighthouse-watch" "beacon-7" "--event" "dusk"
                                      "--data" "{:keeper 7}" "--until" "lit" "--json"]})))]
      (should= ["state" "transition"]
               (mapv #(get (cheshire.core/parse-string %) "type") (str/split-lines out)))))

  (it "a shell-split --data map leaves following options available"
    (let [out (with-out-str
                (should= 0 (sut/run {:fs @mem :root @root :now @now :_raw-args
                                     ["start" "lighthouse-watch" "beacon-7" "--event" "dusk"
                                      "--data" "{:keeper" "7}" "--until" "lit" "--json"]})))]
      (should= ["state" "transition"]
               (mapv #(get (cheshire.core/parse-string %) "type") (str/split-lines out)))))

  (it "a shell-split --data map can end the command"
    (let [received (atom nil)]
      (with-redefs [core/signal! (fn [opts] (reset! received opts))]
        (should= 0 (sut/run {:fs @mem :root @root :_raw-args
                             ["signal" "lighthouse-watch" "beacon-7" "dusk" "--data" "{:keeper" "7}"]})))
      (should= {:keeper 7} (:data @received))))

  (it "a one-word --set map leaves following options available"
    (let [received (atom nil)]
      (with-redefs [core/data! (fn [opts] (reset! received opts) {})]
        (with-out-str
          (should= 0 (sut/run {:fs @mem :root @root :_raw-args
                               ["data" "lighthouse-watch" "beacon-7" "--set" "{:keeper 7}" "--help"]}))))
      ;; --help takes precedence, so data! must not be called.
      (should-be-nil @received)))

  (it "a shell-split --set map leaves following options available"
    (let [out (with-out-str
                (should= 0 (sut/run {:fs @mem :root @root :_raw-args
                                     ["data" "lighthouse-watch" "beacon-7" "--set" "{:keeper" "7}" "--help"]})))]
      (should-contain "Usage: isaac foreman" out)))

  (it "a shell-split --set map can end the command"
    (let [received (atom nil)]
      (with-redefs [core/data! (fn [opts] (reset! received opts) {})]
        (with-out-str
          (should= 0 (sut/run {:fs @mem :root @root :_raw-args
                               ["data" "lighthouse-watch" "beacon-7" "--set" "{:keeper" "7}"]}))))
      (should= {:keeper 7} (:set @received))))

  (it "keeps nested braces and option-looking text inside a shell-split map"
    (let [received (atom nil)]
      (with-redefs [core/signal! (fn [opts] (reset! received opts))]
        (should= 0 (sut/run {:fs @mem :root @root :_raw-args
                             ["signal" "lighthouse-watch" "beacon-7" "dusk" "--data"
                              "{:note" "\"look --here {now}\"" ":nested" "{:keeper" "7}}" "--id" "dusk-1"]})))
      (should= {:note "look --here {now}" :nested {:keeper 7}} (:data @received))
      (should= "dusk-1" (:event-id @received))))

  (it "refuses text after the first EDN map"
    (let [received (atom nil)
          err      (java.io.StringWriter.)]
      (with-redefs [core/signal! (fn [opts] (reset! received opts))]
        (binding [*err* err]
          (should= 1 (sut/run {:fs @mem :root @root :_raw-args
                               ["signal" "lighthouse-watch" "beacon-7" "dusk" "--data" "{:keeper 7} extra"]}))))
      (should-contain "--data must be one EDN map" (str err))
      (should-be-nil @received)))

  (it "retry dispatches pending actions through the CLI"
    (let [received (atom nil)]
      (with-redefs [core/retry! (fn [opts] (reset! received opts))]
        (should= 0 (sut/run {:fs @mem :root @root :_raw-args ["retry" "lighthouse-watch" "beacon-7"]})))
      (should= "beacon-7" (:id @received))))

  (it "double-start reports already exists on stderr and exits 1"
    (let [opts {:fs @mem :root @root :now @now}]
      (with-out-str (sut/run (assoc opts :_raw-args ["start" "lighthouse-watch" "beacon-7"])))
      (let [err (java.io.StringWriter.)]
        (binding [*err* err]
          (should= 1 (sut/run (assoc opts :_raw-args ["start" "lighthouse-watch" "beacon-7"]))))
        (should (re-find #"already exists" (str err))))))

  (it "list --state filters by current state"
    (let [opts {:fs @mem :root @root :now @now}]
      (with-out-str
        (sut/run (assoc opts :_raw-args ["start" "lighthouse-watch" "beacon-7"]))
        (sut/run (assoc opts :_raw-args ["start" "lighthouse-watch" "beacon-9"]))
        (sut/run (assoc opts :_raw-args ["signal" "lighthouse-watch" "beacon-9" "dusk"])))
      (let [out (with-out-str
                  (should= 0 (sut/run (assoc opts :_raw-args ["list" "lighthouse-watch" "--state" "lit"]))))]
        (should (str/includes? out "beacon-9"))
        (should-not (str/includes? out "beacon-7")))))

  (it "starts and signals without watching, printing birth and transition once"
    (let [opts {:fs @mem :root @root :now @now}
          out  (with-out-str
                 (should= 0 (sut/run (assoc opts :_raw-args
                                            ["start" "lighthouse-watch" "beacon-7" "--event" "dusk" "--id" "tide-1"]))))]
      (should= ["beacon-7: dark" "lamp lit" "beacon-7: dark -> lit (dusk)"] (str/split-lines out))
      (should= :lit (:state (isaac.foreman.store/get-instance (assoc opts :machine "lighthouse-watch" :id "beacon-7"))))))

  (it "start --until exits when the event already reached the requested state"
    (let [out (with-out-str
                (should= 0 (sut/run {:fs @mem :root @root :now @now :_raw-args
                                     ["start" "lighthouse-watch" "beacon-7" "--event" "dusk" "--until" "lit"]})))]
      (should= ["beacon-7: dark" "beacon-7: dark -> lit (dusk)"] (str/split-lines out))))

  (it "start --watch prints the event once and keeps following later events"
    (let [opts     {:fs @mem :root @root :now @now}
          followup (atom nil)
          out      (with-out-str
                     (with-redefs [core/signal! (let [original core/signal!]
                                                  (fn [args]
                                                    (let [result (original args)]
                                                      (when (= :dusk (:event args))
                                                        (reset! followup
                                                                (future
                                                                  (binding [*out* (java.io.StringWriter.)]
                                                                    (original (assoc args :event :dawn :event-id "dawn-1"))))))
                                                      result)))]
                       (should= 0 (sut/run (assoc opts :_raw-args
                                                  ["start" "lighthouse-watch" "beacon-7" "--event" "dusk" "--watch" "--until" "dark"])))))]
      (should= ["beacon-7: dark" "beacon-7: dark -> lit (dusk)" "beacon-7: lit -> dark (dawn)"]
               (str/split-lines out))
      (should (some? @followup))
      (should (map? (deref @followup 1000 nil)))))

  (it "signal --watch emits JSON state and one transition per event"
    (let [opts {:fs @mem :root @root :now @now}]
      (with-out-str (sut/run (assoc opts :_raw-args ["start" "lighthouse-watch" "beacon-7"])))
      (let [out (with-out-str
                  (should= 0 (sut/run (assoc opts :_raw-args
                                             ["signal" "lighthouse-watch" "beacon-7" "dusk" "--json" "--watch" "--until" "lit"]))))]
        (should= ["state" "transition"] (mapv #(get (cheshire.core/parse-string %) "type") (str/split-lines out))))))

  (it "refused event with --watch returns failure without following and leaves the birth state"
    (let [opts {:fs @mem :root @root :now @now} err (java.io.StringWriter.)
          out (with-out-str
                (binding [*err* err]
                  (should= 1 (sut/run (assoc opts :_raw-args
                                             ["start" "lighthouse-watch" "beacon-7" "--event" "earthquake" "--watch"])))))]
      (should-contain "no transition for earthquake from dark" (str err))
      (should= "beacon-7: dark\n" out)
      (should= :dark (:state (isaac.foreman.store/get-instance (assoc opts :machine "lighthouse-watch" :id "beacon-7"))))))

  (it "start --event --json --until emits one JSON birth and one JSON transition"
    (let [out (with-out-str
                (should= 0 (sut/run {:fs @mem :root @root :now @now :_raw-args
                                     ["start" "lighthouse-watch" "beacon-7" "--event" "dusk" "--json" "--until" "lit"]})))]
      (should= ["state" "transition"] (mapv #(get (cheshire.core/parse-string %) "type")
                                                (str/split-lines out)))))

  (it "signal --until already satisfied after the event exits without waiting"
    (let [opts {:fs @mem :root @root :now @now}]
      (with-out-str (sut/run (assoc opts :_raw-args ["start" "lighthouse-watch" "beacon-7"])))
      (let [out (with-out-str (should= 0 (sut/run (assoc opts :_raw-args
                                                          ["signal" "lighthouse-watch" "beacon-7" "dusk" "--until" "lit"]))))]
        (should= ["beacon-7: dark" "beacon-7: dark -> lit (dusk)"] (str/split-lines out)))))

  )
