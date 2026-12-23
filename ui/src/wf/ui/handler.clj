;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.handler
  "The UI as a Ring handler built from explicit dependencies:
    :api     function from a request map to a response map (wf.ui.api)
    :config  {:base-path :public-url :auth :session} of the UI settings (wf.ui.config);
             :base-path is the prefix of every link, \"\" or like \"/ui\"
    :clock   java.time.Clock
    :theme   wf.ui.theme/load-theme; the built-in theme if absent

   A screen is a function of [ctx req] returning a view (wf.ui.render.page/response). ctx holds
   the caller's :session, :api and :me (wf.ui.auth); wf.ui.access decides what to show. To add
   screens, add routes with wf.ui.handler/screen in routes; they are behind sign-in and CSRF
   without doing anything. A view may instead be {:redirect url}. Reads with wf.ui.api/fetch!
   that fail become the matching error page. A view with :region is polled (wf.ui.render.poll).

   A posting route uses wf.ui.handler/action: the function returns {:redirect url}, {:view view}
   or {:response ring-response}. Forms that post need layout/csrf-input, and find their fields in
   (:form req). Pieces to build screens from are in wf.ui.views.components and wf.ui.svg.*."
  (:require [clojure.string :as str]
            [com.brunobonacci.mulog :as mu]
            [reitit.ring :as ring]
            [wf.ui.api :as api]
            [wf.ui.auth :as auth]
            [wf.ui.config :as config]
            [wf.ui.render.assets :as assets]
            [wf.ui.render.layout :as layout]
            [wf.ui.render.page :as page]
            [wf.ui.render.poll :as poll]
            [wf.ui.security :as security]
            [wf.ui.svg.diagram :as diagram]
            [wf.ui.theme :as theme]
            [wf.ui.views.admin :as admin]
            [wf.ui.views.batches :as batches]
            [wf.ui.views.bulk :as bulk]
            [wf.ui.views.definitions :as definitions]
            [wf.ui.views.error :as error]
            [wf.ui.views.files :as files]
            [wf.ui.views.home :as home]
            [wf.ui.views.incidents :as incidents]
            [wf.ui.views.jobs :as jobs]
            [wf.ui.views.placeholder :as placeholder]
            [wf.ui.views.repair :as repair]
            [wf.ui.views.reports :as reports]
            [wf.ui.views.runs :as runs])
  (:import (java.time Clock)))

(def embedded-path "/ui")

(defn- under?
  [base uri]
  (or (= uri base) (str/starts-with? uri (str base "/"))))

(defn- set-theme
  [{:keys [base-path] :as ctx} {:keys [form]}]
  (let [{:strs [theme]} form]
    (if-not (some #(= theme (first %)) layout/themes)
      {:status 400 :headers {"Content-Type" "text/plain; charset=utf-8"} :body "Unknown theme"}
      {:status 303
       :headers {"Location" (auth/local-target ctx (get form "return"))
                 "Set-Cookie" (str layout/theme-cookie "=" theme
                                   "; Path=" (if (str/blank? base-path) "/" base-path)
                                   "; Max-Age=" (if (= "system" theme) 0 31536000)
                                   "; SameSite=Lax; HttpOnly")}
       :body ""})))

(defn- failure
  "The page view of a read that failed, else the exception again."
  [e]
  (if-let [r (:wf.ui.api/failed (ex-data e))]
    (error/from-api r)
    (throw e)))

(defn- redirect
  [to]
  {:status 303 :headers {"Location" to "Cache-Control" "private, no-store"} :body ""})

(defn screen
  "The route data of a screen. A whole page first asks who the caller is, and shows why not if
   the core will not say."
  [ctx view]
  {:get (fn [req]
          (let [ctx (auth/request-ctx ctx req)
                {:keys [error] :as answer} (when-not (page/fragment? req) @(:me ctx))
                shown (if error
                        (error/from-api answer)
                        (try (view ctx req)
                             (catch clojure.lang.ExceptionInfo e (failure e))))]
            (cond
              ;; a poll that fails keeps what is shown
              (poll/poll? req) (poll/answer req (:region shown))
              (:redirect shown) (redirect (:redirect shown))
              :else (page/response ctx req shown))))})

(defn action
  "The handler of a route that does something, or downloads."
  [ctx f]
  (fn [req]
    (let [ctx (auth/request-ctx ctx req)
          {to :redirect :keys [view response]} (try (f ctx req)
                                                    (catch clojure.lang.ExceptionInfo e
                                                      {:view (failure e)}))]
      (cond
        to (redirect to)
        response response
        :else (page/response ctx req view)))))

(def ^:private screens
  {"/" home/page
   "/admin" admin/home
   "/definitions" definitions/index
   "/incidents" incidents/index
   "/jobs" jobs/index
   "/batches" batches/index
   "/reports" reports/durations
   "/runs" runs/index})

(defn- routes
  [{:keys [assets] :as ctx}]
  (-> [["/theme" {:post (fn [req] (set-theme ctx req))}]
       ["/assets/:file" {:get (fn [{{:keys [file]} :path-params :as req}]
                                (or (assets/response assets file)
                                    (page/response ctx req (error/page 404))))}]
       ["/definitions/:id" (screen ctx definitions/detail)]
       ["/definitions/:id/suspend" {:post (action ctx #(definitions/suspension %1 %2 true))}]
       ["/definitions/:id/activate" {:post (action ctx #(definitions/suspension %1 %2 false))}]
       ["/runs/bulk" {:get (:get (screen ctx #(bulk/screen %1 %2 runs/query-of)))
                      :post (action ctx bulk/start)}]
       ["/runs/:id" (screen ctx runs/detail)]
       ["/runs/:id/variables" {:get (:get (screen ctx repair/variable))
                               :post (action ctx repair/set-variable)}]
       ["/runs/:id/variables/upload" {:post (action ctx repair/upload-variable)}]
       ["/runs/:id/suspend" {:post (action ctx #(repair/suspension %1 %2 true))}]
       ["/runs/:id/activate" {:post (action ctx #(repair/suspension %1 %2 false))}]
       ["/runs/:id/cancel" {:get (:get (screen ctx repair/confirm-cancel))
                            :post (action ctx repair/cancel)}]
       ["/runs/:id/modify" {:get (:get (screen ctx repair/modify))
                            :post (action ctx repair/apply-modification)}]
       ["/runs/:id/migrate" {:get (:get (screen ctx repair/migrate))
                             :post (action ctx repair/apply-migration)}]
       ["/runs/:id/restart" {:get (:get (screen ctx repair/restart))
                             :post (action ctx repair/apply-restart)}]
       ["/files/:id" {:get (action ctx files/download)}]
       ["/incidents/group/:group" (screen ctx incidents/detail)]
       ["/incidents/group/:group/retry" (screen ctx incidents/retry)]
       ["/jobs/retry" (screen ctx jobs/retry-jobs)]
       ["/jobs/:id" (screen ctx jobs/detail)]
       ["/jobs/:id/retries" {:post (action ctx #(jobs/set-retries %1 %2 :job))}]
       ["/jobs/:id/due" {:post (action ctx jobs/set-due-date)}]
       ["/external-tasks" (screen ctx jobs/external-index)]
       ["/external-tasks/retry" (screen ctx jobs/retry-external-tasks)]
       ["/external-tasks/:id" (screen ctx jobs/external-detail)]
       ["/external-tasks/:id/retries" {:post (action ctx #(jobs/set-retries %1 %2 :external))}]
       ["/reports/backlog" (screen ctx reports/backlog)]
       ["/reports/heatmap" (screen ctx reports/heatmap)]
       ["/reports/decisions" (screen ctx reports/decisions)]
       ["/reports/engine" (screen ctx reports/engine)]
       ["/batches/bulk" {:post (action ctx batches/create)}]
       ["/batches/:id" (screen ctx batches/detail)]
       ["/batches/:id/suspend" {:post (action ctx #(batches/suspension %1 %2 true))}]
       ["/batches/:id/activate" {:post (action ctx #(batches/suspension %1 %2 false))}]
       ["/batches/:id/delete" {:get (:get (screen ctx batches/confirm-delete))
                               :post (action ctx batches/delete)}]]
      (into (admin/routes (partial screen ctx) (partial action ctx)))
      (into (auth/routes ctx))
      (into (for [[path title] layout/sections]
              [path (screen ctx (get screens path (placeholder/page path title)))]))))

(defn- wrap-errors
  [handler ctx]
  (fn [req]
    (try
      (handler req)
      (catch Exception e
        (mu/log ::request-failed :mulog/level :error :uri (:uri req) :exception e)
        (page/response ctx req (error/page 500))))))

(defn- wrap-base-path
  "Routes see paths relative to the base path; anything outside it is not found."
  [handler {:keys [base-path] :as ctx}]
  (fn [{:keys [uri] :as req}]
    (cond
      (str/blank? base-path) (handler req)
      (under? base-path uri) (let [path (subs uri (count base-path))]
                               (handler (assoc req :uri (if (= "" path) "/" path))))
      :else (page/response ctx (assoc req :uri "/") (error/page 404)))))

(defn handler
  [{api-fn :api :keys [config ^Clock clock] ui-theme :theme}]
  (let [ui-theme (or ui-theme (theme/load-theme nil))
        ctx {:api api-fn
             :clock clock
             :base-path (:base-path config "")
             :theme ui-theme
             :assets (assets/load-assets ui-theme)
             :signin (auth/settings config clock)
             :poll-seconds (:poll-seconds config 5)
             :max-upload-bytes (:max-upload-bytes config security/max-upload-bytes)
             :diagrams (diagram/cache)}
        failure (fn [status] (fn [req] (page/response (auth/request-ctx ctx req) req (error/page status))))]
    (-> (ring/ring-handler
         (ring/router (routes ctx) {:conflicts nil})
         (ring/create-default-handler {:not-found (failure 404)
                                       :method-not-allowed (failure 405)
                                       :not-acceptable (failure 404)}))
        (auth/wrap ctx)
        (wrap-errors ctx)
        (wrap-base-path ctx)
        (security/wrap-headers (:public-url config)))))

(defn embed
  "The core handler with the UI mounted at /ui, calling it in memory. The UI reads its own
   settings and theme."
  [core-handler]
  (let [profile (config/profile-from-env)
        cfg (config/check-auth profile (config/load-config profile))
        ui (handler {:api (api/in-memory core-handler)
                     :config (assoc (select-keys cfg [:public-url :auth :session :poll-seconds :max-upload-bytes])
                                    :base-path embedded-path)
                     :clock (Clock/systemUTC)
                     :theme (theme/load-theme)})]
    (fn [{:keys [uri] :as req}]
      (if (under? embedded-path uri)
        (ui req)
        (core-handler req)))))
