;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.repair-test
  "Repairing single runs and runs in bulk, against the real core."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.ui.browse-test]
            [wf.ui.support :as s :refer [send!]]
            [wf.ui.views.bulk :as bulk]))

(def ^:private each-kind @#'wf.ui.browse-test/each-kind)
(def ^:private deploy! @#'wf.ui.browse-test/deploy!)
(def ^:private start! @#'wf.ui.browse-test/start!)
(def ^:private grant! @#'wf.ui.browse-test/grant!)
(def ^:private command @#'wf.ui.browse-test/command)
(def ^:private rows @#'wf.ui.browse-test/rows)
(def ^:private body @#'wf.ui.browse-test/body)
(def ^:private definitions @#'wf.ui.browse-test/definitions)
(def ^:private post-core @#'wf.ui.browse-test/post)

(defn- redeploy!
  "Deploys a changed order model as its next version; its definition id."
  [{:keys [core]
    :as env}]
  (let [b "xxBOUNDARYxx"
        xml (str/replace (slurp "test/ui/models/order.bpmn") "Review the order" "Check the order")
        body (str "--" b "\r\nContent-Disposition: form-data; name=\"name\"\r\n\r\norder\r\n"
                  "--" b "\r\nContent-Disposition: form-data; name=\"f\"; filename=\"order.bpmn\"\r\n"
                  "Content-Type: application/octet-stream\r\n\r\n" xml "\r\n--" b "--\r\n")]
    (post-core core "/api/deployments" (str "multipart/form-data; boundary=" b) body)
    (get (definitions env) "order")))

(defn- post
  "Posts a form of the UI, with the token of the session."
  [{:keys [b]
    :as env} path form]
  (send! b :post path :form (assoc form "csrf" (s/csrf {:body (body env "/")}))))

(defn- location
  [response]
  (get-in response [:headers "Location"]))

(defn- hidden
  [html field-name]
  (second (re-find (re-pattern (str "name=\"" field-name "\" type=\"hidden\" value=\"([^\"]*)\""))
                   html)))

(defn- run-of
  [env run-id]
  (first (rows env "/api/runs" (str "run-id=" run-id))))

(defn- steps
  "Open step ids by element id."
  [env run-id]
  (update-vals (group-by #(last (str/split (get % "process-step-id") #"/"))
                         (rows env "/api/steps" (str "run-id=" run-id "&open=true&limit=1000")))
               #(mapv (fn [s] (get s "step-id")) %)))

(defn- variables
  [env run-id]
  (into {} (map (juxt #(get % "name") #(get % "value")))
        (rows env "/api/variables" (str "run-id=" run-id))))

(defn- finish-batch!
  [env response]
  (is (= 303 (:status response)) (:body response))
  (let [batch-id (subs (str (location response)) (count "/batches/"))]
    (loop [n 0]
      (when (and (< n 40) (seq (rows env "/api/batches" (str "batch-id=" batch-id))))
        (doseq [j (rows env "/api/jobs" (str "batch-id=" batch-id "&limit=100"))]
          (command env {"command" "job/execute" "job-id" (get j "job-id")}))
        (recur (inc n))))
    (is (empty? (rows env "/api/batches" (str "batch-id=" batch-id))))))

(defn- conflict
  [response text]
  (is (= 409 (:status response)) (:body response))
  (is (str/includes? (:body response) text) (:body response)))

(deftest variables-are-edited
  (each-kind
   (fn [env]
     (deploy! env "order")
     (let [run (start! env "order")
           path (str "/runs/" run "/variables")
           assign! (fn [form] (post env path (merge {"name" "v"} form)))]
       (testing "the run offers each operation as a link or a button"
         (let [html (body env (str "/runs/" run))]
           (doseq [id ["add-variable" "suspend" "modify" "migrate" "cancel"]]
             (is (str/includes? html (str "id=\"" id "\"")) id))
           (is (not (str/includes? html "id=\"restart\"")))))
       (testing "types are read from the text"
         (doseq [[type text expected] [["string" "two\r\nlines" "two\nlines"]
                                       ["boolean" "true" true]
                                       ["long" " 42 " 42]
                                       ["double" "1.5" 1.5]
                                       ["json" "{\"a\":[1,2]}" {"a" [1 2]}]]]
           (let [r (assign! {"type" type "value" text})]
             (is (= (str "/runs/" run "?tab=variables") (location r)) (:body r))
             (is (= expected (get (variables env run) "v")) type))))
       (testing "the edit screen holds the value"
         (let [html (body env (str path "?name=v&scope=" run))]
           (is (str/includes? html "id=\"value\""))
           (is (str/includes? html "{&quot;a&quot;:[1,2]}"))
           (is (str/includes? html "id=\"remove\"")))
         (is (str/includes? (body env (str "/runs/" run "?tab=variables")) "id=\"edit-")))
       (testing "what does not fit is said, and keeps what was typed"
         (doseq [[type text] [["long" "forty"] ["boolean" "yes"] ["json" "{"] ["date" "soon"]
                              ["short" "99999"]]]
           (let [r (assign! {"type" type "value" text})]
             (is (= 400 (:status r)) type)
             (is (str/includes? (:body r) "role=\"alert\"") type)
             (is (str/includes? (:body r) (str ">" (str/replace text "{" "{") "</textarea>"))
                 type)))
         (is (str/includes? (:body (assign! {"type" "short" "value" "99999"})) ">v: "))
         (is (= {"a" [1 2]} (get (variables env run) "v"))))
       (testing "removing"
         (is (= 303 (:status (assign! {"remove" "true"}))))
         (is (not (contains? (variables env run) "v"))))
       (testing "a run that has ended"
         (command env {"command" "run/cancel" "run-id" run})
         (conflict (send! (:b env) :get path) "The run has ended."))
       (is (= 404 (:status (send! (:b env) :get (str "/runs/" (random-uuid) "/variables")))))))))

(deftest objects-and-files-are-edited
  (each-kind
   (fn [env]
     (deploy! env "order")
     (let [run (start! env "order")
           path (str "/runs/" run "/variables")
           upload! (fn [fields]
                     (send! (:b env) :post (str path "/upload")
                            :multipart (merge {"csrf" (s/csrf {:body (body env "/")})} fields)))
           file (fn [filename text]
                  {:filename filename :type "text/plain" :content (.getBytes ^String text "UTF-8")})
           row (fn [n] (some #(when (= n (get % "name")) %)
                             (rows env "/api/variables" (str "run-id=" run))))
           content (fn [n] (:body (send! (:b env) :get (str "/files/" (get (row n) "file-id")))))
           edit (fn [n] (body env (str path "?name=" n "&scope=" run)))]
       (testing "an object keeps its format and class"
         (is (= 303 (:status (post env path {"name" "o" "type" "object" "value" "<a/>"
                                             "format" "application/xml" "class" "Order"}))))
         (is (= ["object" "<a/>" "application/xml" "Order"]
                (map #(get (row "o") %) ["type" "value" "format" "class"])))
         (let [html (edit "o")]
           (is (str/includes? html "value=\"application/xml\""))
           (is (str/includes? html "value=\"Order\""))))
       (testing "what is refused"
         (doseq [[fmt text] [["application/json" "{"]
                             ["" "x"]
                             ["application/x-java-serialized-object" "rO0ABXQ="]]]
           (is (= 400 (:status (post env path {"name" "p" "type" "object" "value" text
                                               "format" fmt})))
               fmt))
         (is (nil? (row "p"))))
       (testing "uploading and replacing a file"
         (is (str/includes? (body env path) "type=\"file\""))
         (let [r (upload! {"name" "f" "as" "file" "file" (file "../a.txt" "one")})]
           (is (= (str "/runs/" run "?tab=variables") (location r)) (:body r)))
         (is (= ["a.txt" "text/plain"] (map #(get (row "f") %) ["filename" "mime"])))
         (is (= "one" (slurp (content "f"))))
         (is (str/includes? (edit "f") "Replace the content"))
         (is (= 303 (:status (upload! {"name" "f" "scope" run "as" "file"
                                       "file" (file "b.txt" "two")}))))
         (is (= "two" (slurp (content "f")))))
       (testing "bytes"
         (is (= 303 (:status (upload! {"name" "b" "as" "bytes" "file" (file "x" "abc")}))))
         (is (= "bytes" (get (row "b") "type")))
         (is (not (str/includes? (edit "b") "id=\"value\""))))
       (testing "nothing chosen, too large, forged and signed out"
         (is (= 400 (:status (upload! {"name" "g" "as" "file"}))))
         (is (= 413 (:status (upload! {"name" "g" "as" "file"
                                       "file" (file "big" (apply str (repeat 10485761 \a)))}))))
         (is (= 403 (:status (send! (:b env) :post (str path "/upload")
                                    :multipart {"name" "g" "file" (file "a" "a")}))))
         (reset! (:jar (:b env)) {})
         (is (not= 303 (:status (send! (:b env) :post (str path "/upload")
                                       :multipart {"name" "g" "file" (file "a" "a")}))))
         (is (nil? (row "g"))))))))

(deftest suspend-activate-cancel
  (each-kind
   (fn [env]
     (deploy! env "order")
     (let [run (start! env "order")]
       (is (= 303 (:status (post env (str "/runs/" run "/suspend") {}))))
       (is (= "suspended" (get (run-of env run) "status")))
       (let [html (body env (str "/runs/" run))]
         (is (str/includes? html "id=\"activate\""))
         (is (not (str/includes? html "id=\"modify\""))))
       (is (= 303 (:status (post env (str "/runs/" run "/activate") {}))))
       (is (= "active" (get (run-of env run) "status")))
       (testing "cancel is confirmed first"
         (let [html (body env (str "/runs/" run "/cancel"))]
           (is (str/includes? html "1 open step"))
           (is (str/includes? html "cannot be undone")))
         (is (= "active" (get (run-of env run) "status")))
         (is (= (str "/runs/" run)
                (location (post env (str "/runs/" run "/cancel") {"reason" "duplicate"}))))
         (is (some? (get (run-of env run) "ended-at"))))
       (testing "once ended, refused with the core's message"
         (conflict (post env (str "/runs/" run "/cancel") {}) "ended")
         (conflict (post env (str "/runs/" run "/suspend") {}) "ended")
         (conflict (send! (:b env) :get (str "/runs/" run "/cancel")) "The run has ended."))))))

(deftest modify-a-run
  (each-kind
   (fn [env]
     (deploy! env "order")
     (let [run (start! env "order")
           path (str "/runs/" run "/modify")
           review (first (get (steps env run) "review"))]
       (testing "the steps can be picked without the diagram"
         (let [html (body env path)]
           (is (str/includes? html "<svg"))
           (is (str/includes? html "id=\"start.charge\""))
           (is (str/includes? html (str "id=\"cancel." review "\"")))
           (is (str/includes? html "id=\"review\""))))
       (testing "nothing chosen"
         (is (= 400 (:status (post env path {})))))
       (let [form {"start.charge" "before" (str "cancel." review) "true" "annotation" "stuck"}
             shown (post env path form)]
         (testing "shown before it is done"
           (is (= 200 (:status shown)))
           (is (str/includes? (:body shown) "Start before Charge the card"))
           (is (str/includes? (:body shown) "Cancel Review the order"))
           (is (str/includes? (:body shown) "id=\"apply\""))
           (is (= ["review"] (keys (steps env run)))))
         (is (= (str "/runs/" run) (location (post env path (assoc form "confirmed" "true")))))
         (is (= ["charge"] (keys (steps env run)))))
       (testing "a suspended run refuses"
         (command env {"command" "run/suspend" "run-id" run})
         (conflict (post env path {"start.review" "before" "confirmed" "true"}) "suspended"))))))

(deftest migrate-a-run
  (each-kind
   (fn [env]
     (deploy! env "order")
     (let [run (start! env "order")
           source (get (run-of env run) "definition-id")
           target (redeploy! env)
           path (str "/runs/" run "/migrate")]
       (is (not= source target))
       (testing "choosing the target"
         (let [html (body env path)]
           (is (str/includes? html "id=\"key\""))
           (is (str/includes? html "Now on order v1"))
           (is (str/includes? html (str "id=\"target-" target "\"")))))
       (testing "the suggested mapping"
         (let [html (body env (str path "?target=" target))]
           (is (str/includes? html "id=\"map.review\""))
           (is (str/includes? html "name=\"map.review\" type=\"hidden\" value=\"review\""))
           (is (str/includes? html "id=\"migrate\""))))
       (testing "an empty mapping cannot be applied"
         (let [html (body env (str path "?checked=true&target=" target))]
           (is (str/includes? html "Map at least one step."))
           (is (not (str/includes? html "id=\"migrate\"")))))
       (testing "then the run moves"
         (is (= (str "/runs/" run)
                (location (post env path {"target" target "map.review" "review"}))))
         (is (= target (get (run-of env run) "definition-id"))))
       (testing "a run that has ended"
         (command env {"command" "run/cancel" "run-id" run})
         (conflict (send! (:b env) :get path) "The run has ended."))))))

(deftest restart-a-run
  (each-kind
   (fn [env]
     (deploy! env "order")
     (let [run (start! env "order" :business-key "o-1")
           path (str "/runs/" run "/restart")]
       (testing "not while it runs"
         (conflict (send! (:b env) :get path) "The run is not finished.")
         (conflict (post env path {"start.review" "before"}) "run"))
       (command env {"command" "run/cancel" "run-id" run})
       (is (str/includes? (body env (str "/runs/" run)) "id=\"restart\""))
       (is (str/includes? (body env path) "id=\"start.review\""))
       (is (= 400 (:status (post env path {}))))
       (let [r (post env path {"start.review" "before"})
             new-run (some-> (location r) (subs (count "/runs/")))]
         (is (= 303 (:status r)) (:body r))
         (is (not= run new-run))
         (is (= ["review"] (keys (steps env new-run))))
         (is (= "o-1" (get (run-of env new-run) "business-key"))))))))

(defn- choices
  "Values of a select's options, without the empty one."
  [html id]
  (let [select (re-find (re-pattern (str "(?s)<select[^>]*id=\"" id "\".*?</select>")) html)]
    (mapv second (re-seq #"value=\"([^\"]+)\"" (str select)))))

(deftest instances-and-flows-are-chosen
  (each-kind
   (fn [env]
     (deploy! env "batches")
     (let [run (start! env "batches")
           path (str "/runs/" run "/modify")
           [one two] (get (steps env run) "count")
           counted #(set (get (steps env run) "count"))]
       (testing "steps are named by what they are"
         (let [html (body env (str "/runs/" run "?tab=steps"))]
           (is (str/includes? html "multi instance body"))
           (is (str/includes? html "sub process"))
           (is (not (str/includes? html ">activity<")))))
       (testing "the drawing, each instance, a parent for a start and the flows are offered"
         (let [html (body env path)]
           (is (str/includes? html "class=\"d-pick\""))
           (is (str/includes? html "name=\"pick\""))
           (is (str/includes? html (str "id=\"cancel." one "\"")))
           (is (str/includes? html (str "id=\"cancel." two "\"")))
           (is (str/includes? html "id=\"flow.i2\""))
           (is (< 2 (count (choices html "ancestor.count"))))))
       (testing "a start under the chosen instance, and one instance cancelled"
         (let [[_ under] (choices (body env path) "ancestor.count")
               form {"start.count" "before" "ancestor.count" under (str "cancel." one) "true"}
               shown (post env path form)]
           (is (str/includes? (:body shown) "Start before Count items"))
           (is (str/includes? (:body shown) " under "))
           (is (not (str/includes? (:body shown) "Confirm changes to -")))
           (let [r (post env path (assoc form "confirmed" "true"))]
             (is (= 303 (:status r)) (:body r)))
           (is (= 2 (count (counted))))
           (is (contains? (counted) two))
           (is (not (contains? (counted) one)))))
       (testing "a start along a flow"
         (let [[under] (choices (body env path) "ancestor.i2")
               r (post env path {"flow.i2" "true" "ancestor.i2" under "confirmed" "true"})]
           (is (= 303 (:status r)) (:body r))
           (is (= 1 (count (get (steps env run) "wait")))))
         (is (str/includes? (body env (str "/runs/" run "?tab=steps"))
                            "intermediate catch event")))))))

(deftest bulk-operations
  (each-kind
   (fn [env]
     (deploy! env "order")
     (let [runs (vec (repeatedly 2 #(start! env "order")))
           id (get (definitions env) "order")
           preview (fn [op & [more]]
                     (let [html (body env (str "/runs/bulk?definition-key=order&op=" op more))]
                       [(hidden html "ids") html]))
           start (fn [op ids form]
                   (finish-batch! env (post env "/runs/bulk" (merge {"op" op "ids" ids} form))))
           states (fn [] (set (map #(get (run-of env %) "status") runs)))]
       (testing "the run list offers them"
         (let [html (body env "/runs?definition-key=order")]
           (doseq [op ["cancel" "suspend" "activate" "variables" "modify" "migrate" "restart"]]
             (is (str/includes? html (str "id=\"bulk-" op "\"")) op))))
       (let [[ids html] (preview "suspend")]
         (is (str/includes? html "<strong>2 runs</strong>"))
         (start "suspend" ids {})
         (is (= #{"suspended"} (states)))
         (start "activate" ids {})
         (is (= #{"active"} (states)))
         (testing "variables"
           (is (= 400 (:status (post env "/runs/bulk" {"op" "variables" "ids" ids "name" "n"
                                                       "type" "long" "value" "{"}))))
           (start "variables" ids {"name" "n" "type" "long" "value" "7"})
           (is (= [7 7] (map #(get (variables env %) "n") runs)))))
       (testing "one version needs no choosing"
         (let [html (body env "/runs/bulk?op=modify")]
           (is (str/includes? html "<strong>2 runs</strong>"))
           (is (str/includes? html "id=\"cancelall.review\""))
           (is (str/includes? html "name=\"flow."))))
       (testing "modify"
         (let [[ids html] (preview "modify" (str "&definition-id=" id))]
           (is (str/includes? html "id=\"cancelall.review\""))
           (start "modify" ids {"cancelall.review" "true" "start.charge" "before"})
           (is (= [["charge"] ["charge"]] (map #(keys (steps env %)) runs)))))
       (testing "cancel, then restart"
         (let [[ids] (preview "cancel")]
           (start "cancel" ids {"reason" "bulk"})
           (is (every? #(get (run-of env %) "ended-at") runs)))
         (let [[ids html] (preview "restart" (str "&definition-id=" id))]
           (is (str/includes? html "<strong>2 runs</strong>"))
           (is (= 400 (:status (post env "/runs/bulk" {"op" "restart" "ids" ids
                                                       "definition-id" id}))))
           (start "restart" ids {"definition-id" id "start.review" "before"})
           (is (= 2 (count (rows env "/api/runs" "open=true&definition-key=order"))))))
       (testing "nothing matches"
         (is (str/includes? (body env "/runs/bulk?op=cancel&definition-key=none")
                            "nothing to do")))
       (is (= 404 (:status (send! (:b env) :get "/runs/bulk?op=delete"))))))))

(deftest bulk-migrate
  (each-kind
   (fn [env]
     (deploy! env "order")
     (let [run (start! env "order")
           source (get (run-of env run) "definition-id")
           _ (deploy! env "events")
           target (get (definitions env) "events")
           base (str "/runs/bulk?op=migrate&definition-id=" source)]
       (testing "choosing a target of another key"
         (is (str/includes? (body env (str base "&key=events")) (str "id=\"target-" target "\""))))
       (testing "a mapping that fails lists the runs"
         (let [html (body env (str base "&target=" target "&checked=true&map.review=wait"))]
           (is (str/includes? html "id=\"check\""))))
       (testing "the runs move to the next version"
         (let [other (start! env "order")
               v2 (redeploy! env)
               html (body env (str base "&target=" v2))
               ids (hidden html "ids")]
           (is (str/includes? html "<strong>2 runs</strong>"))
           (testing "each version has a preview of its own"
             (let [later (start! env "order")
                   mixed (body env "/runs/bulk?op=migrate&definition-key=order")]
               (is (str/includes? mixed (str "id=\"source-" source "\"")))
               (is (str/includes? mixed (str "id=\"source-" v2 "\"")))
               (is (not (str/includes? mixed "name=\"ids\"")))
               (is (= [later]
                      (str/split (hidden (body env (str "/runs/bulk?op=suspend&definition-id=" v2))
                                         "ids")
                                 #" ")))))
           (finish-batch! env (post env "/runs/bulk" {"op" "migrate" "ids" ids
                                                      "definition-id" source "target" v2
                                                      "map.review" "review"}))
           (is (= [v2 v2] (map #(get (run-of env %) "definition-id") [run other])))))
       (testing "forged and incomplete starts are refused"
         (is (= 400 (:status (post env "/runs/bulk" {"op" "migrate" "ids" run
                                                     "definition-id" source})))))))))

(deftest the-migration-preview-checks-every-run
  (let [ids (vec (repeatedly 950 random-uuid))
        calls (atom 0)
        api (fn [refuse]
              (fn [{:keys [query]}]
                (swap! calls inc)
                (let [asked (str/split (get query "run-ids") #",")]
                  (if (some #{refuse} asked)
                    {:error :invalid :message "no"}
                    {:body {:runs (mapv (fn [id] {:run-id id}) asked)}}))))
        plan (fn [refuse] (#'bulk/plan-of {:api (api refuse)} "a" "b" nil ids))]
    (is (= (map str ids) (map :run-id (:runs (:body (plan nil))))))
    (is (= 10 @calls))
    (is (= :invalid (:error (plan (str (peek ids))))))))

(deftest bulk-counts-are-typed
  (each-kind
   (fn [env]
     (deploy! env "order")
     (dotimes [_ 11] (start! env "order"))
     (let [html (body env "/runs/bulk?op=suspend")
           ids (hidden html "ids")]
       (is (str/includes? html "name=\"confirm\""))
       (is (= 400 (:status (post env "/runs/bulk" {"op" "suspend" "ids" ids}))))
       (is (empty? (rows env "/api/batches" "")))))))

(deftest what-is-not-permitted-is-hidden-and-refused
  (each-kind
   (fn [env]
     (deploy! env "order")
     (let [run (start! env "order")]
       (grant! env "ro" :process-definition "*" #{:read :read-instance})
       (grant! env "ro" :process-instance "*" #{:read})
       (reset! (:as env) "ro")
       (let [html (body env (str "/runs/" run))]
         (doseq [id ["add-variable" "suspend" "modify" "migrate" "cancel"]]
           (is (not (str/includes? html (str "id=\"" id "\""))) id)))
       (is (not (str/includes? (body env "/runs") "id=\"bulk-")))
       (doseq [p ["variables" "cancel" "modify" "migrate" "restart"]]
         (is (= 403 (:status (send! (:b env) :get (str "/runs/" run "/" p)))) p))
       (doseq [[p form] [["variables" {"name" "a" "type" "string" "value" "x"}]
                         ["suspend" {}]
                         ["cancel" {}]
                         ["modify" {"start.charge" "before" "confirmed" "true"}]
                         ["migrate" {"target" (str (random-uuid)) "map.review" "review"}]
                         ["restart" {"start.review" "before"}]]]
         (is (contains? #{403 404} (:status (post env (str "/runs/" run "/" p) form))) p))
       (is (= 403 (:status (send! (:b env) :get "/runs/bulk?op=cancel"))))
       (is (= 403 (:status (post env "/runs/bulk" {"op" "cancel" "ids" run}))))
       (reset! (:as env) "admin")
       (is (= "active" (get (run-of env run) "status")))))))
