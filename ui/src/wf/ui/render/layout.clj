;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.render.layout
  "The frame of every page: top menu, drop-down menu on phones, theme switch."
  (:require [charred.api :as json]
            [clojure.string :as str]
            [wf.ui.access :as access]
            [wf.ui.security :as security]))

;; :needs hides the link unless a rule grants one of those on some id (wf.ui.access)
(def sections
  (let [definitions [[:process-definition :read] [:decision-definition :read]]
        runs [[:process-instance :read] [:process-definition :read-instance]]]
    [["/" "Home"]
     ["/definitions" "Definitions" definitions]
     ["/runs" "Runs" runs]
     ["/incidents" "Incidents" runs]
     ["/jobs" "Jobs" runs]
     ["/batches" "Batches" [[:batch :read]]]
     ["/reports" "Reports" (conj runs [:decision-definition :read])]
     ["/admin" "Admin" [[:user :read] [:group :read] [:authorization :read]]]]))

(def themes [["system" "System"] ["light" "Light"] ["dark" "Dark"]])

(def theme-cookie "wf_theme")

;; htmx 4 evaluates hx-on, js: values and filters, which the CSP forbids, so none are used.
;; It adds no style element, inherits only where written, and leaves a proxy's error pages out.
(def ^:private htmx-config
  (json/write-json-str {"includeIndicatorCSS" false
                        "implicitInheritance" false
                        "noSwap" [204 304 502 504]}))

(defn url
  "A link within the UI."
  [ctx path]
  (str (:base-path ctx) path))

(defn chosen-theme
  "The theme chosen with the switch; \"system\" when none."
  [req]
  (let [cookies (get-in req [:headers "cookie"] "")
        chosen (second (re-find (re-pattern (str "(?:^|;\\s*)" theme-cookie "=(light|dark)(?:;|$)"))
                                cookies))]
    (or chosen "system")))

(defn- asset
  [ctx named]
  (url ctx (str "/assets/" named)))

(defn- brand
  "The product name after each theme's logo, or the default mark."
  [{:keys [assets theme] :as ctx}]
  [:a.brand {:href (url ctx "/")}
   (for [mode [:light :dark]
         :let [only (str "only-" (name mode))]]
     (if-let [logo (get-in assets [:logos mode])]
       [:img.logo {:class only :src (asset ctx logo) :alt ""}]
       [:span.mark {:class only :aria-hidden "true"} "\u25c6"]))
   " " (:name theme)])

(defn- nav
  [ctx active]
  [:ul
   (for [[path label needs] sections
         :when (or (nil? needs) (access/any-grant? ctx needs))]
     [:li [:a {:href (url ctx path) :aria-current (when (= path active) "page")} label]])])

(defn csrf-input
  "The hidden field every form that posts needs."
  [ctx]
  [:input {:type "hidden" :name security/csrf-field :value (get-in ctx [:session :csrf])}])

(defn- theme-form
  [ctx {:keys [uri query-string] :as req}]
  (let [current (chosen-theme req)]
    [:form.themes {:method "post" :action (url ctx "/theme")}
     (csrf-input ctx)
     [:input {:type "hidden" :name "return"
              :value (str (url ctx uri) (when query-string (str "?" query-string)))}]
     [:fieldset
      [:legend "Theme"]
      (for [[value label] themes]
        [:button {:type "submit" :name "theme" :value value
                  :aria-pressed (str (= value current))}
         label])]]))

(def ^:private utc-toggle
  [:button.utc {:type "button" :data-utc-toggle true :aria-pressed "false" :hidden true}
   "Show UTC times"])

(defn- account
  "Who is signed in, and the way out."
  [{:keys [session signin] :as ctx}]
  (let [{:keys [user-id groups]} (access/me ctx)
        {:keys [mode gateway]} signin]
    (list
     [:p.who (or user-id (:user session))]
     (when (seq groups) [:p.groups (str/join ", " groups)])
     (when (or (= :oidc mode) (:logout-url gateway))
       [:form {:method "post" :action (url ctx "/auth/logout")}
        (csrf-input ctx)
        [:button {:type "submit"} "Sign out"]]))))

(defn- header
  "Without a session only the name and the time switch are of use."
  [{:keys [session] :as ctx} req active]
  (if-not session
    [:header.top (brand ctx) utc-toggle]
    [:header.top
     (brand ctx)
     [:nav.bar {:aria-label "Main"} (nav ctx active)]
     [:details.menu.display
      [:summary "Theme"]
      [:div.panel (theme-form ctx req) utc-toggle]]
     [:details.menu.user
      [:summary [:span.sr-only "Account "] (or (:user-id (access/me ctx)) (:user session))]
      [:div.panel (account ctx)]]
     [:details.menu.phone
      [:summary {:aria-label "Menu"} [:span {:aria-hidden "true"} "\u2630"]]
      [:div.panel
       [:nav {:aria-label "Main"} (nav ctx active)]
       (theme-form ctx req)
       utc-toggle
       (account ctx)]]]))

(defn- title-of
  [{:keys [theme]} {:keys [title]}]
  [:title (str title " - " (:name theme))])

(defn fragment
  "What htmx swaps into main; it takes the title from the response."
  [ctx {:keys [content] :as view}]
  (list (title-of ctx view) content))

(defn document
  [{:keys [assets session] :as ctx} req {:keys [active content] :as view}]
  (let [named #(asset ctx (get-in assets [:names %]))
        chosen (chosen-theme req)]
    [:html {:lang "en" :data-theme (when-not (= "system" chosen) chosen)}
     [:head
      [:meta {:charset "utf-8"}]
      [:meta {:name "viewport" :content "width=device-width, initial-scale=1"}]
      [:meta {:name "htmx-config" :content htmx-config}]
      (title-of ctx view)
      (when-let [target (:refresh view)]
        [:meta {:http-equiv "refresh" :content (str "0;url=" target)}])
      [:link {:rel "icon" :href "data:,"}]
      [:link {:rel "stylesheet" :href (named "theme.css")}]
      [:link {:rel "stylesheet" :href (named "app.css")}]
      [:script {:src (named "htmx.min.js") :defer true}]
      [:script {:src (named "app.js") :defer true}]]
     ;; htmx requests send the CSRF token from here
     [:body (when session
              {"hx-headers:inherited" (json/write-json-str {security/csrf-header (:csrf session)})})
      [:a.skip {:href "#main"} "Skip to content"]
      (header ctx req active)
      [:main#main {:tabindex "-1"} content]
      [:div#announce.sr-only {:aria-live "polite"}]]]))
