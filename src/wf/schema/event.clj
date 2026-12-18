(ns wf.schema.event
  "Event log schemas (DESIGN 6.3). `registry` maps :type to {:version n :data schema}; `Event`
  is the full stored event (header + data) and `Decided` the header-less form returned by decide.
  Types: :run/started :step/started :step/completed :step/cancelled :flow/taken :variable/set
  :variable/removed :call/started :task/created :task/assigned :task/updated :task/ended
  :task/identity-added :task/identity-removed :note/added :note/changed :note/removed
  :job/created :job/failed :job/completed
  :job/updated :job-definition/updated :subscription/opened :incident/raised
  :incident/resolved :compensation/subscribed :compensation/removed :incident/annotated :decision/evaluated :run/modified
  :run/migrated :run/imported :run/import-withdrawn :run/ended :operation/annotated
  :history/removal-time-set :history/deleted :stream/purged :period/archived
  :period/export-rewritten :period/dropped :period/restored :deployment/created
  :deployment/deleted :definition/created :definition/hidden :definition/suspension-set
  :definition/time-to-live-set
  :definition/subscribed :definition/unsubscribed :run/suspension-set, and on identity and
  access-rule streams :identity/user-created -updated -deleted -unlocked,
  :identity/password-changed, :identity/group-created -updated -deleted,
  :identity/membership-added -removed and :access-rule/created -updated -deleted, and on filter
  streams :filter/created -updated -deleted (query and properties are JSON text). Identity events
  never carry a password or hash.
  Deployment and definition streams use the base period 1970-01-01 and no root. Resource bytes
  are rows of wf.files owned by the deployment; events carry their name, size and SHA-256 (hex).
  A deployment's deletion also appends :definition/hidden to each of its definition streams.
  A compensation subscription closes with :compensation/removed, or with the run.
  Closing: there is no closing event for :subscription/opened or :job/created. A subscription or
  job closes with the :step/completed or :step/cancelled of its :step-id, and a consumed job also
  with :job/completed. Every open one belongs to a live token, so a run that ended has none open
  (DESIGN 12); the log alone suffices to rebuild the open set.
  :job/created :repeat is the remainder of a timer cycle to re-arm after the job fires (not :topic).
  Only :variable/set (and :decision/evaluated inputs/outputs) hold values; others refer to a
  variable by the :seq of its :variable/set."
  (:require [malli.core :as m]
            [malli.error :as me]
            [wf.schema.value :as v]))

(def stream-kinds
  [:run :run-history :task :decision :deployment :definition :batch :identity :access-rule
   :filter :tombstone :archive])

(def SeqNo [:int {:min 1}])
(def Name [:string {:min 1 :max 16}])
(def Text :string)
(def Id :uuid)
(def MaybeId [:maybe :uuid])

(defn- obj [& fields] (into [:map {:closed true}] fields))

;; language that evaluated the expression behind the event
(def ^:private language
  [:language {:optional true} (obj [:name :string] [:version :string])])

(def ModifyInstruction
  [:multi {:dispatch :kind}
   [:start-before [:map [:kind [:= :start-before]] [:element-id :string] [:scope {:optional true} :uuid]]]
   [:start-after [:map [:kind [:= :start-after]] [:element-id :string] [:scope {:optional true} :uuid]]]
   [:start-transition [:map [:kind [:= :start-transition]] [:flow-id :string]]]
   [:cancel [:map [:kind [:= :cancel]] [:step-id :uuid]]]])

(def ^:private user-data
  (obj [:user-id :string]
       [:first-name {:optional true} [:maybe :string]]
       [:last-name {:optional true} [:maybe :string]]
       [:email {:optional true} [:maybe :string]]))

(def ^:private group-data
  (obj [:group-id :string]
       [:name {:optional true} [:maybe :string]]
       [:group-type {:optional true} [:maybe :string]]))

(def ^:private user-ref (obj [:user-id :string]))

(def ^:private membership-data (obj [:user-id :string] [:group-id :string]))

(def ^:private rule-data
  (obj [:effect [:enum :global :grant :revoke]]
       [:user-id [:maybe :string]]
       [:group-id [:maybe :string]]
       [:resource-type :string]
       [:resource-id :string]
       [:permissions [:vector {:gen/max 3} :string]]))

(def ^:private filter-data
  (obj [:resource-type :string]
       [:name :string]
       [:owner {:optional true} [:maybe :string]]
       [:query :string]
       [:properties {:optional true} [:maybe :string]]))

(def ^:private DecisionInput
  (obj [:id :string] [:label {:optional true} :string] [:value v/Value]))

(def ^:private DecisionOutput
  (obj [:id {:optional true} :string]
       [:label {:optional true} :string]
       [:name {:optional true} :string]
       [:rule-id {:optional true} :string]
       [:rule-order {:optional true} :int]
       [:value v/Value]))

(def registry
  {:run/started
   {:version 1
    :data (obj [:definition-id Id]
               [:root-id Id]
               [:business-key {:optional true} [:maybe :string]]
               [:parent {:optional true} [:maybe (obj [:run-id Id] [:step-id Id])]])}
   :step/started
   {:version 1
    :data (obj [:step-id Id] [:process-step :string] [:scope Id]
               ;; a compensation handler, and a compensated scope taking over a completed step
               [:thrown-by {:optional true} Id]
               [:records {:optional true} Id])}
   :compensation/subscribed
   {:version 1
    :data (obj [:subscription-id Id] [:scope-id Id] [:activity :string] [:process-step :string]
               [:holder {:optional true} Id])}
   :compensation/removed
   {:version 1
    :data (obj [:subscription-id Id])}
   :step/completed
   {:version 1
    :data (obj [:step-id Id] [:process-step :string])}
   :step/cancelled
   {:version 1
    :data (obj [:step-id Id] [:process-step :string]
               [:reason {:optional true} [:enum :interrupted :terminated :error :modified :canceled]])}
   :flow/taken
   {:version 1
    :data (obj [:flow-id :string] [:from-step Id] [:to-step Id] language)}
   :variable/set
   {:version 1
    :data (obj [:name :string]
               [:scope Id]
               ;; of a task-local variable, whose :scope is the task
               [:task-id {:optional true} Id]
               [:step-id {:optional true} Id]
               [:value v/Value]
               [:replaces {:optional true} [:maybe SeqNo]]
               language)}
   :variable/removed
   {:version 1
    :data (obj [:name :string] [:scope Id] [:set-seq SeqNo])}
   :call/started
   {:version 1
    :data (obj [:step-id Id] [:process-step :string] [:called-run-id Id])}
   :task/created
   {:version 1
    :data (obj [:task-id Id]
               ;; absent on a standalone task
               [:step-id {:optional true} Id]
               [:process-step {:optional true} :string]
               [:parent-id {:optional true} MaybeId]
               ;; the id the client chose, when it is not a UUID or a number
               [:client-id {:optional true} :string]
               [:owner {:optional true} [:maybe :string]]
               [:delegation {:optional true} [:maybe [:enum "pending" "resolved"]]]
               [:name {:optional true} [:maybe :string]]
               [:assignee {:optional true} [:maybe :string]]
               [:candidate-users {:optional true} [:vector {:gen/max 3} :string]]
               [:candidate-groups {:optional true} [:vector {:gen/max 3} :string]]
               [:due {:optional true} [:maybe v/Instant*]]
               [:priority {:optional true} :int]
               [:description {:optional true} [:maybe :string]]
               [:follow-up {:optional true} [:maybe v/Instant*]]
               [:form-key {:optional true} [:maybe :string]])}
   :task/assigned
   {:version 1
    :data (obj [:task-id Id] [:assignee [:maybe :string]]
               [:action {:optional true} [:enum :claim :assign :unclaim :delegate :resolve]])}
   ;; every mutable field but the assignee, as they are afterwards
   :task/updated
   {:version 1
    :data (obj [:task-id Id]
               [:name [:maybe :string]]
               [:description [:maybe :string]]
               [:owner [:maybe :string]]
               [:delegation [:maybe [:enum "pending" "resolved"]]]
               [:priority :int]
               [:due [:maybe v/Instant*]]
               [:follow-up [:maybe v/Instant*]]
               [:parent-id {:optional true} MaybeId])}
   ;; a standalone task only; a process task ends with its step
   :task/ended
   {:version 1
    :data (obj [:task-id Id] [:status [:enum :completed :deleted]])}
   :task/identity-added
   {:version 1
    :data (obj [:task-id Id] [:user-id {:optional true} :string] [:group-id {:optional true} :string]
               [:role :string])}
   :task/identity-removed
   {:version 1
    :data (obj [:task-id Id] [:user-id {:optional true} :string] [:group-id {:optional true} :string]
               [:role :string])}
   :note/added
   {:version 1
    :data (obj [:note-id Id] [:kind [:enum :comment :attachment]]
               [:task-id {:optional true} Id]
               [:process-instance-id {:optional true} Id]
               [:name {:optional true} [:maybe :string]]
               [:type {:optional true} [:maybe :string]]
               [:text {:optional true} [:maybe :string]]
               [:url {:optional true} [:maybe :string]]
               [:file-id {:optional true} Id]
               [:size {:optional true} :int]
               [:sha256 {:optional true} :string])}
   :note/changed
   {:version 1
    :data (obj [:note-id Id] [:text :string])}
   :note/removed
   {:version 1
    :data (obj [:note-id Id])}
   :job/created
   {:version 1
    :data (obj [:job-id Id]
               [:step-id {:optional true} Id]
               [:process-step {:optional true} :string]
               [:kind [:enum :timer :async :external-task]]
               [:phase {:optional true} [:enum :before :after]]
               ;; id of the timeout task listener
               [:listener {:optional true} :string]
               [:flows {:optional true} [:vector {:gen/max 3} :string]]
               [:exclusive {:optional true} :boolean]
               [:due {:optional true} [:maybe v/Instant*]]
               [:topic {:optional true} :string]
               [:suspended {:optional true} :boolean]
               ;; of an external task that is not a service task
               [:activity-type {:optional true} :string]
               [:repeat {:optional true} [:maybe :string]]
               [:retries {:optional true} [:int {:min 0 :max 100}]]
               [:priority {:optional true} :int])}
   :job/failed
   {:version 1
    :data (obj [:job-id Id]
               [:message {:optional true} [:maybe :string]]
               [:details {:optional true} [:maybe :string]]
               [:retries [:int {:min 0 :max 100}]]
               [:retry-at {:optional true} [:maybe v/Instant*]]
               [:worker-id {:optional true} :string])}
   :job/completed
   {:version 1
    :data (obj [:job-id Id])}
   :job/updated
   {:version 1
    :data (obj [:job-id Id]
               [:retries {:optional true} [:int {:min 0 :max 100}]]
               [:due {:optional true} v/Instant*]
               [:priority {:optional true} :int]
               [:suspended {:optional true} :boolean])}
   :job-definition/updated
   {:version 1
    :data (obj [:job-definition-id Id]
               [:suspended {:optional true} :boolean]
               [:priority {:optional true} [:maybe :int]]
               [:include-jobs {:optional true} :boolean])}
   :subscription/opened
   {:version 1
    :data (obj [:subscription-id Id] [:step-id Id]
               [:kind [:enum :message :signal :conditional :timer]]
               [:name {:optional true} :string]
               [:correlation-key {:optional true} [:maybe :string]])}
   :incident/raised
   {:version 1
    :data (obj [:incident-id Id]
               [:step-id {:optional true} Id]
               [:process-step {:optional true} :string]
               [:kind [:enum :failed-job :failed-external-task :unhandled-error :expression]]
               [:message {:optional true} [:maybe :string]]
               [:job-id {:optional true} Id]
               language)}
   :incident/resolved
   {:version 1
    :data (obj [:incident-id Id] [:reason {:optional true} [:enum :resolved :deleted]])}
   :incident/annotated
   {:version 1
    :data (obj [:incident-id Id] [:annotation [:maybe :string]])}
   :decision/evaluated
   {:version 1
    :data (obj [:decision-key :string]
               [:definition-id Id]
               [:decision-name {:optional true} :string]
               [:hit-policy {:optional true} :string]
               [:aggregation {:optional true} :string]
               [:collect-result {:optional true} :double]
               [:step-id {:optional true} Id]
               [:process-step {:optional true} :string]
               [:parent-id {:optional true} Id]
               [:removal-time {:optional true} [:maybe v/Instant*]]
               [:inputs [:vector {:gen/max 3} DecisionInput]]
               [:outputs [:vector {:gen/max 3} DecisionOutput]])}
   :run/modified
   {:version 1
    :data (obj [:instructions [:vector {:gen/max 3} ModifyInstruction]])}
   :run/migrated
   {:version 1
    :data (obj [:from-definition-id Id] [:to-definition-id Id]
               [:mapping [:map-of {:gen/max 3} :string :string]])}
   :run/imported
   {:version 1
    :data (obj [:source :string]
               [:source-id :string]
               [:history-stream-id {:optional true} Id])}
   :run/import-withdrawn
   {:version 1
    :data (obj [:source :string] [:reason {:optional true} :string])}
   :run/ended
   {:version 1
    :data (obj [:status [:enum :completed :canceled :failed]]
               [:reason {:optional true} :string])}
   :operation/annotated
   {:version 1
    :data (obj [:target-op-id Id] [:annotation [:maybe :string]])}
   :history/removal-time-set
   {:version 1
    :data (obj [:removal-time [:maybe v/Instant*]]
               [:strategy {:optional true} [:enum :end :start :absolute]])}
   :history/deleted
   {:version 1
    :data (obj [:target-stream-id Id]
               [:mode [:enum :hide :erase :purge]]
               [:seqs [:vector {:gen/max 3} SeqNo]]
               [:reason {:optional true} :string])}
   :deployment/created
   {:version 1
    :data (obj [:name {:optional true} [:maybe :string]]
               [:source {:optional true} [:maybe :string]]
               [:resources [:vector {:gen/max 3}
                            (obj [:file-id Id] [:name :string]
                                 [:media-type {:optional true} [:maybe :string]]
                                 [:size [:int {:min 0}]] [:sha256 :string])]]
               [:activation-time {:optional true} [:maybe v/Instant*]])}
   :deployment/deleted
   {:version 1
    :data (obj [:cascade :boolean]
               [:mode [:enum :hide :erase :purge]])}
   :definition/created
   {:version 1
    :data (obj [:kind [:enum :process :decision :requirements]]
               [:key :string]
               [:version [:int {:min 1}]]
               [:deployment-id Id]
               [:file-id Id]
               [:sha256 :string]
               [:name {:optional true} [:maybe :string]]
               [:category {:optional true} [:maybe :string]]
               [:version-tag {:optional true} [:maybe :string]]
               [:time-to-live {:optional true} [:maybe :string]]
               [:parent-id {:optional true} [:maybe Id]]
               [:suspended {:optional true} :boolean]
               [:startable {:optional true} :boolean]
               [:jobs {:optional true}
                [:vector {:gen/max 3}
                 (obj [:process-step :string]
                      [:variant :string]
                      [:type :string]
                      [:configuration :string])]])}
   :definition/hidden
   {:version 1
    :data (obj [:deployment-id Id])}
   :definition/time-to-live-set
   {:version 1
    :data (obj [:time-to-live :string])}
   :definition/suspension-set
   {:version 1
    :data (obj [:suspended :boolean])}
   :definition/subscribed
   {:version 1
    :data (obj [:subscriptions [:vector {:gen/max 3}
                                (obj [:subscription-id Id] [:element-id :string]
                                     [:kind [:enum :message :signal :conditional]]
                                     [:name {:optional true} :string])]])}
   :definition/unsubscribed
   {:version 1
    :data (obj)}
   :run/suspension-set
   {:version 1
    :data (obj [:suspended :boolean])}
   :identity/user-created {:version 1 :data user-data}
   :identity/user-updated {:version 1 :data user-data}
   :identity/user-deleted {:version 1 :data user-ref}
   :identity/user-unlocked {:version 1 :data user-ref}
   :identity/password-changed {:version 1 :data user-ref}
   :identity/group-created {:version 1 :data group-data}
   :identity/group-updated {:version 1 :data group-data}
   :identity/group-deleted {:version 1 :data (obj [:group-id :string])}
   :identity/membership-added {:version 1 :data membership-data}
   :identity/membership-removed {:version 1 :data membership-data}
   :access-rule/created {:version 1 :data rule-data}
   :access-rule/updated {:version 1 :data rule-data}
   :access-rule/deleted {:version 1 :data (obj)}
   :filter/created {:version 1 :data filter-data}
   :filter/updated {:version 1 :data filter-data}
   :filter/deleted {:version 1 :data (obj)}
   :period/archived
   {:version 1
    :data (obj [:period :string]
               [:manifest-hash :string]
               [:events :int]
               [:streams :int]
               [:first-seal :int]
               [:last-seal :int])}
   :period/export-rewritten
   {:version 1
    :data (obj [:period :string]
               [:manifest-hash :string]
               [:revision :int]
               [:streams-purged :int]
               [:streams-erased :int])}
   :period/dropped
   {:version 1
    :data (obj [:period :string])}
   :period/restored
   {:version 1
    :data (obj [:period :string])}
   :stream/purged
   {:version 1
    :data (obj [:target-stream-id Id]
               [:target-kind :keyword]
               [:mode [:enum :erase :purge]]
               [:through-seq SeqNo]
               [:last-hash :string]
               [:deleted-at v/Instant*]
               [:deleted-by {:optional true} [:maybe :string]]
               [:deletion-op-id Id]
               [:reason {:optional true} :string])}})

(def types (vec (sort (keys registry))))

(def Header
  [[:stream/kind (into [:enum] stream-kinds)]
   [:stream/id Id]
   [:seq SeqNo]
   [:op-id Id]
   [:subject-id [:maybe Id]]
   [:actor [:maybe :string]]
   [:at v/Instant*]
   [:tenant-id :nil]
   [:root-id {:optional true} [:maybe Id]]
   [:recorded-at {:optional true} [:maybe v/Instant*]]])

(defn- branch [header? [t {:keys [version data]}]]
  [t (into [:map {:closed true}
            [:type [:= t]]
            [:version (if header? [:int {:min 1 :max version}] [:= version])]
            [:data data]]
           (if header?
             Header
             [[:subject-id {:optional true} [:maybe Id]]]))])

(defn- multi [header?]
  (into [:multi {:dispatch :type}] (map #(branch header? %)) registry))

(def Event (multi true))

;; header-less form emitted by decide; the shell adds the header
(def Decided (multi false))

(def validator (m/validator Event))
(def decided-validator (m/validator Decided))

(defn valid? [e] (validator e))

(defn explain
  "Humanized errors, or nil when valid."
  [e]
  (some-> (m/explain Event e) me/humanize))

(defn decided-explain [e]
  (some-> (m/explain Decided e) me/humanize))

(defn data-schema [t] (get-in registry [t :data]))

(defn current-version [t] (get-in registry [t :version]))

(defn decided
  "Build a header-less event at the current version."
  ([t data] (decided t data nil))
  ([t data subject-id]
   (cond-> {:type t :version (current-version t) :data data}
     subject-id (assoc :subject-id subject-id))))

(defn generator
  "test.check generator for Event (requires test.check on the classpath)."
  []
  ((requiring-resolve 'malli.generator/generator) Event))
