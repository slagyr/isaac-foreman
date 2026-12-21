(ns isaac.foreman-feature-bootstrap
  "Loaded after isaac.**-steps. Drops colliding step templates so foreman
   features can share the foundation/session/server step surface without
   ambiguous matches (isaac-iz35 / isaac-hooks pattern)."
  (:require
    [clojure.string :as str]
    [gherclj.core :as g]
    [isaac.agent.llm.api.grover :as grover]
    [isaac.agent.session.store.spi :as sessions]
    [isaac.agent.spec-helper :as helper]
    [isaac.agent.turn.worker :as worker]
    [isaac.foundation.cli-steps :as cli-steps]
    [isaac.foundation.logger :as log]))

(log/set-output! :memory)

(defonce ^:private parse-argv-wrapped?
  (do
    (alter-var-root #'cli-steps/parse-argv
      (fn [orig]
        (fn [args]
          (orig (if-let [id (g/get :turn-id)]
                  (str/replace args "#turn-id" id)
                  args)))))
    true))

(defn- reply-waiting? []
  (some grover/waiting? (some-> (sessions/registered-store) sessions/in-flight-sessions)))

(defn- await-cli-turns! []
  (let [idle (future (worker/await-idle!))]
    (try
      (helper/await-condition #(or (realized? idle) (reply-waiting?)) 30000)
      (when (realized? idle) @idle)
      (finally
        (future-cancel idle)))))

;; The feature harness runs CLI commands inside the test process, which also
;; owns the queue worker for ordinary scenarios. A fresh-shell scenario must
;; temporarily model a process without a worker; its queued turn is driven
;; explicitly by the later `turn queue ticks` step. Postflight only waits for
;; turns started by the in-process server, never triggers a new queue pass.
;; An intentionally held reply needs the next step (e.g. suspend) to run first.
(cli-steps/register-isaac-run-postflight!
  (fn []
    (await-cli-turns!)
    (when-let [output (g/get :output)]
      (when-let [[_ id] (re-find #"submitted\s+([a-z0-9-]+)" output)]
        (g/assoc! :turn-id id)))))

(def ^:private session-ns 'isaac.agent.session.session-steps)
(def ^:private configurator-ns 'isaac.http.configurator-steps)
(def ^:private harness-ns 'isaac.foundation.harness-config-steps)
(def ^:private server-ns 'isaac.http.server-steps)

(defn- without-templates [entries templates]
  (let [drop? (set (or templates []))]
    (vec (remove #(contains? drop? (:template %)) entries))))

(defn- server-owns-config? [registry]
  (some (fn [[ns-sym entries]]
          (when (= ns-sym server-ns)
            (some #(= "config:" (:template %)) entries)))
        registry))

(when-let [registry-var (some-> (find-ns 'gherclj.core) ns-interns (get 'registry))]
  (swap! @registry-var
         (fn [m]
           (into {}
                 (map (fn [[ns-sym entries]]
                        [ns-sym
                         (cond
                           (= ns-sym configurator-ns)
                           (without-templates entries ["default Grover setup"])

                           (= ns-sym session-ns)
                           (without-templates entries
                                              (cond-> []
                                                (server-owns-config? m) (conj "config:")))

                           (= ns-sym harness-ns)
                           (without-templates entries
                                              (when (server-owns-config? m) ["config:"]))

                           :else entries)]))
                 m))))
