;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns differential.authz
  "Records Camunda 7.24's allow/deny for differential.authz-matrix.

   Needs CAMUNDA_URL: Camunda Run with camunda.bpm.authorization.enabled and
   camunda.bpm.run.auth.enabled set to true, a fresh database and admin demo/demo.

     CAMUNDA_URL=http://localhost:18089 clojure -M:dev:test -m differential.authz

   Three decisions per combo, as that user: /authorization/check on the deployment id and on
   \"*\", and whether GET /deployment lists it."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [differential.authz-matrix :as m]
            [hato.client :as http]
            [wf.authz :as authz]))

(def ^:private base (str (System/getenv "CAMUNDA_URL") "/engine-rest"))
(def ^:private client (delay (http/build-http-client {:version :http-1.1})))

(defn- call
  [method path & {:keys [body user query multipart tries] :or {tries 3} :as opts}]
  (let [resp (http/request
              (cond-> {:method method :url (str base path) :http-client @client
                       :basic-auth {:user (or user "demo") :pass (if user "pw" "demo")}
                       :throw-exceptions? false :as :string}
                query (assoc :query-params query)
                body (assoc :body (json/write-json-str body) :content-type :json)
                multipart (assoc :multipart multipart)))]
    (cond
      (< (:status resp) 300) (when-not (str/blank? (:body resp)) (json/read-json (:body resp)))
      (and (= :get method) (< 1 tries)) (call method path (assoc opts :tries (dec tries)))
      :else (throw (ex-info (str method " " path " " (:status resp) " " (:body resp)) {})))))

(defn- each!
  [f coll]
  (vec (mapcat (fn [chunk] (mapv deref (mapv #(future (f %)) chunk)))
               (partition-all 8 coll))))

(defn- deploy!
  []
  (get (call :post "/deployment/create"
             :multipart [{:name "deployment-name" :content "authz"}
                         {:name "a.bpmn" :file-name "a.bpmn"
                          :content (slurp "test/differential/models/dep.bpmn")}])
       "id"))

(defn- create-rule!
  [{:keys [type user-id group-id resource-id permissions]}]
  (get (call :post "/authorization/create"
             :body (cond-> {:type ({:global 0 :grant 1 :revoke 2} type)
                            :resourceType m/resource-type
                            :resourceId resource-id
                            :permissions (mapv (comp str/upper-case name) permissions)}
                     user-id (assoc :userId user-id)
                     group-id (assoc :groupId group-id)))
       "id"))

(defn- ids
  [matrix i]
  (let [p (str (name matrix) i)]
    [(str "u" p) (str "g" p) (str "h" p)]))

(defn- setup!
  [matrix deployment combos]
  (each! (fn [[i combo]]
           (let [[u g h] (ids matrix i)]
             (call :post "/user/create" :body {:profile {:id u :firstName u :lastName u}
                                               :credentials {:password "pw"}})
             (doseq [group (cond-> [g] (= :pairs matrix) (conj h))]
               (call :post "/group/create" :body {:id group :name group :type "t"})
               (call :put (str "/group/" group "/members/" u)))
             (run! create-rule! (m/rules combo [nil nil] deployment u g h))))
         (map-indexed vector combos)))

(defn- set-up?
  [matrix combos]
  (let [[u] (ids matrix (dec (count combos)))]
    (= 1 (get (call :get "/user/count" :query {"id" u}) "count"))))

(defn- decide-camunda
  [matrix deployment i]
  (let [[u] (ids matrix i)
        check (fn [rid]
                (get (call :get "/authorization/check" :user u
                           :query {"permissionName" "READ" "resourceName" "Deployment"
                                   "resourceType" m/resource-type "resourceId" rid})
                     "authorized"))]
    [(check deployment)
     (check "*")
     (= 1 (get (call :get "/deployment/count" :user u :query {"id" deployment}) "count"))]))

(defn- bits
  [xs]
  (apply str (map #(if % \1 \0) xs)))

(defn -main
  [& _]
  ;; a rerun on the same database keeps the principals already created
  (let [deployment (or (get (first (call :get "/deployment" :query {"name" "authz"})) "id")
                       (deploy!))
        results
        (into {}
              (for [matrix [:full :pairs]
                    :let [combos @(m/matrices matrix)]]
                (do
                  (println "setting up" matrix (count combos) "principals")
                  (when-not (set-up? matrix combos)
                    (setup! matrix deployment combos))
                  [matrix
                   (vec (for [gstate (m/variants matrix)]
                          (let [globals (mapv create-rule! (m/rules [] gstate deployment nil nil nil))
                                got (each! #(decide-camunda matrix deployment %) (range (count combos)))
                                ours (mapv (fn [i combo]
                                             (let [[u g h] (ids matrix i)
                                                   rs (m/rules combo gstate deployment u g h)
                                                   p {:user-id u :groups (cond-> [g] (= :pairs matrix) (conj h))}
                                                   ok #(authz/authorized? rs p m/resource-type % :read)]
                                               [(ok deployment) (ok "*") (ok deployment)]))
                                           (range) combos)
                                diffs (keep (fn [[i c o]] (when (not= c o) [i (combos i) c o]))
                                            (map vector (range) got ours))]
                            (run! #(call :delete (str "/authorization/" %)) globals)
                            (println matrix gstate "differences:" (count diffs))
                            (run! println (take 5 diffs))
                            {:global gstate
                             :check (bits (map first got))
                             :star (bits (map second got))
                             :list (bits (map #(nth % 2) got))
                             :differences (count diffs)})))])))]
    (spit "test/differential/recorded/authz-matrix.edn" (str (pr-str results) "\n"))
    (let [all (apply concat (vals results))]
      (println "decisions:" (reduce + (map #(* 3 (count (:check %))) all))
               "combos differing:" (reduce + (map :differences all))))
    (shutdown-agents)))
