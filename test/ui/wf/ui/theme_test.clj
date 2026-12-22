;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.theme-test
  (:require [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [wf.ui.handler :as handler]
            [wf.ui.theme :as theme])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.time Clock)))

(defn- theme-file
  "A ui.edn with that content in a new directory, beside the named files."
  [content & {:as beside}]
  (let [dir (.toFile (Files/createTempDirectory "theme" (make-array FileAttribute 0)))]
    (doseq [[file text] beside]
      (spit (io/file dir file) text))
    (let [f (io/file dir "ui.edn")]
      (spit f (if (string? content) content (pr-str content)))
      (str f))))

(defn- failure
  [file]
  (try (theme/load-theme file) nil
       (catch Exception e {:message (ex-message e) :data (ex-data e)})))

(deftest defaults
  (let [{:keys [light dark logos] product :name} (theme/load-theme nil)]
    (is (= "Workflow" product))
    (is (= "#92450f" (:accent light)))
    (is (= "#e07a45" (:accent dark)))
    (is (= (set theme/colour-keys) (set (keys light)) (set (keys dark))))
    (is (= {} logos))))

(deftest partial-override-merges
  (let [built-in (theme/load-theme nil)
        t (theme/load-theme (theme-file {:name "Acme" :light {:accent "#123"}}))]
    (is (= "Acme" (:name t)))
    (is (= (assoc (:light built-in) :accent "#123") (:light t)))
    (is (= (:dark built-in) (:dark t)))
    (is (str/includes? (theme/stylesheet t) "--accent: #123;"))))

(deftest invalid-files
  (testing "unknown key"
    (is (= [[:light :acent]] (get-in (failure (theme-file {:light {:acent "#000"}})) [:data :paths])))
    (is (= [[:fonts]] (get-in (failure (theme-file {:fonts {}})) [:data :paths]))))
  (testing "invalid colour"
    (doseq [colour ["red" "#12" "#1234" "#000; } body { display: none" "#000\n"]]
      (let [{:keys [message data]} (failure (theme-file {:dark {:bg colour}}))]
        (is (= [[:dark :bg]] (:paths data)) colour)
        (is (str/includes? (str message) "[:dark :bg]")))))
  (testing "missing logo"
    (let [{:keys [message data]} (failure (theme-file {:light {:logo "nope.svg"}}))]
      (is (= [[:light :logo]] (:paths data)))
      (is (str/includes? message "nope.svg"))))
  (testing "logo of another type, or absolute"
    (is (some? (failure (theme-file {:light {:logo "logo.gif"}} "logo.gif" "x"))))
    (is (some? (failure (theme-file {:light {:logo "/etc/logo.svg"}})))))
  (testing "not EDN, no file"
    (is (some? (failure (theme-file "{:name"))))
    (is (some? (failure "no/such/ui.edn")))))

(deftest branding-is-served
  (let [svg "<svg xmlns=\"http://www.w3.org/2000/svg\"/>"
        t (theme/load-theme (theme-file {:name "A <b>" :light {:logo "l.svg" :accent "#abc"}} "l.svg" svg))
        h (handler/handler {:api (fn [_] {:status 200 :body {:user-id "alice"}})
                            :config {:auth {:mode :gateway :gateway {:header "x-token"}}
                                     :session {:old-keys []}}
                            :clock (Clock/systemUTC)
                            :theme t})
        fetch #(h {:request-method :get :uri % :headers {"x-token" "t"}})
        body (:body (fetch "/"))
        [_ logo] (re-find #"src=\"(/assets/logo-light\.[0-9a-f]{12}\.svg)\"" body)
        [_ sheet] (re-find #"href=\"(/assets/theme\.[0-9a-f]{12}\.css)\"" body)]
    (is (str/includes? body "<title>Home - A &lt;b&gt;</title>"))
    (is (str/includes? body "<img alt=\"\" class=\"logo only-light\""))
    (is (str/includes? body "<span aria-hidden=\"true\" class=\"mark only-dark\">"))
    (let [{:keys [headers] :as resp} (fetch logo)]
      (is (= "image/svg+xml" (get headers "Content-Type")))
      (is (str/includes? (get headers "Content-Security-Policy") "sandbox"))
      (is (= svg (slurp (:body resp)))))
    (is (str/includes? (slurp (:body (fetch sheet))) "--accent: #abc;"))))

(deftest stylesheet-covers-both-schemes
  (let [css (theme/stylesheet (theme/load-theme nil))]
    (is (str/starts-with? css ":root { color-scheme: light; --bg: #f7f3ee;"))
    (is (str/includes? css ":root[data-theme=\"dark\"] { color-scheme: dark; --bg: #111113;"))
    (is (str/includes? css "@media (prefers-color-scheme: dark)")))
  (is (not (re-find #"#[0-9a-fA-F]{3,6}\b" (slurp (io/resource "wf/ui/public/app.css"))))))
