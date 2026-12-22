;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.handler-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.ui.handler :as handler]
            [wf.ui.render.layout :as layout]
            [wf.ui.support :as s :refer [send!]])
  (:import (java.time Clock)))

(defn- ui
  "A signed-in browser: a gateway always sends a token and the core lets the caller do anything."
  ([] (ui ""))
  ([base]
   (s/browser (handler/handler {:api (fn [_]
                                       {:status 200 :body {:user-id "alice" :authorization? false}})
                                :config {:base-path base
                                         :auth {:mode :gateway :gateway {:header "x-token"}}
                                         :session {:old-keys []}}
                                :clock (Clock/systemUTC)})
              {"x-token" "t"})))

(defn- asset-paths
  [html]
  (map second (re-seq #"(?:href|src)=\"([^\"]*/assets/[^\"]+)\"" html)))

(deftest home-page
  (let [{:keys [status headers body]} (send! (ui) :get "/")]
    (is (= 200 status))
    (is (= "text/html; charset=utf-8" (get headers "Content-Type")))
    (is (= "private, no-store" (get headers "Cache-Control")))
    (is (= "nosniff" (get headers "X-Content-Type-Options")))
    (is (= "same-origin" (get headers "Referrer-Policy")))
    (is (str/starts-with? body "<!DOCTYPE html><html lang=\"en\">"))
    (is (str/includes? body "<title>Home - Workflow</title>"))
    (testing "nothing inline"
      (is (not (re-find #"<script(?![^>]*\bsrc=)|<style|\sstyle=|\son[a-z]+=" body))))))

(deftest sections
  (let [h (ui)]
    (doseq [[path label] layout/sections]
      (let [{:keys [status body]} (send! h :get path)]
        (is (= 200 status) path)
        (is (str/includes? body (str "aria-current=\"page\" href=\"" path "\">" label)) path)))))

(deftest fragments
  (let [h (ui)]
    (testing "htmx gets the content only"
      (let [{:keys [body headers]} (send! h :get "/runs" :headers {"hx-request" "true"})]
        (is (str/starts-with? body "<title>Runs - Workflow</title>"))
        (is (not (str/includes? body "<header")))
        (is (= "HX-Request, HX-History-Restore-Request" (get headers "Vary")))))
    (testing "history restore gets the page"
      (is (str/starts-with? (:body (send! h :get "/runs" :headers {"hx-request" "true"
                                                                   "hx-history-restore-request" "true"}))
                            "<!DOCTYPE html>")))))

(deftest assets
  (let [h (ui)
        paths (asset-paths (:body (send! h :get "/")))]
    (is (= 4 (count paths)))
    (doseq [path paths]
      (is (re-find #"/assets/[a-z.]+\.[0-9a-f]{12}(\.min)?\.(css|js)$|\.min\.[0-9a-f]{12}\.js$" path) path)
      (let [{:keys [status headers]} (send! h :get path)]
        (is (= 200 status) path)
        (is (= "public, max-age=31536000, immutable" (get headers "Cache-Control")))))
    (is (= 404 (:status (send! h :get "/assets/app.css"))))
    (is (= 404 (:status (send! h :get "/assets/..%2Fconfig.edn"))))))

(deftest errors
  (let [h (ui)]
    (let [{:keys [status body]} (send! h :get "/nope")]
      (is (= 404 status))
      (is (str/includes? body "Page not found")))
    (is (= 405 (:status (send! h :post "/runs" :form {"csrf" (s/csrf (send! h :get "/"))}))))))

(deftest a-read-that-fails-in-an-action
  (let [refused (fn [_ _]
                  (throw (ex-info "no" {:wf.ui.api/failed {:status 403 :error :forbidden :message "no"}})))
        post (handler/action {:theme {:name "Workflow"}} refused)]
    (is (= 403 (:status (post {:headers {"hx-request" "true"}}))))))

(deftest base-path
  (let [h (ui "/wfui")
        {:keys [status body]} (send! h :get "/wfui")]
    (is (= 200 status))
    (is (str/includes? body "href=\"/wfui/runs\""))
    (is (every? #(str/starts-with? % "/wfui/assets/") (asset-paths body)))
    (is (= 200 (:status (send! h :get "/wfui/runs"))))
    (is (= 404 (:status (send! h :get "/runs"))))
    (is (= 404 (:status (send! h :get "/wfuix"))))))

(defn- set-theme
  [h base form]
  (let [token (s/csrf (send! h :get (str base "/")))]
    (send! h :post (str base "/theme") :form (assoc form "csrf" token))))

(deftest theme-switch
  (let [h (ui)]
    (testing "sets the cookie and returns"
      (let [{:keys [status headers] :as resp} (set-theme h "" {"theme" "dark" "return" "/runs?a=1"})]
        (is (= 303 status))
        (is (= "/runs?a=1" (get headers "Location")))
        (is (= "wf_theme=dark; Path=/; Max-Age=31536000; SameSite=Lax; HttpOnly"
               (first (s/set-cookies resp))))))
    (testing "system removes it"
      (is (str/includes? (first (s/set-cookies (set-theme h "" {"theme" "system"}))) "Max-Age=0")))
    (testing "only local targets"
      (doseq [target ["https://evil.test/" "//evil.test" "/\\evil.test" "/\r\nx" ""]]
        (is (= "/" (get-in (set-theme h "" {"theme" "light" "return" target}) [:headers "Location"]))
            target))
      (is (= "/wfui/" (get-in (set-theme (ui "/wfui") "/wfui" {"theme" "light" "return" "/admin"})
                              [:headers "Location"]))))
    (testing "bad input"
      (is (= 400 (:status (set-theme h "" {"theme" "blue"})))))
    (testing "the cookie chooses the page's theme"
      (let [themed #(:body (send! (ui) :get "/" :headers {"cookie" %}))]
        (is (str/includes? (themed "a=1; wf_theme=dark") "<html data-theme=\"dark\" lang=\"en\">"))
        (is (not (str/includes? (themed "wf_theme=<x>") "data-theme")))))))
