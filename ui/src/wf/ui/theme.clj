;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.theme
  "Themes and branding (ui.edn): schema, merge over the built-in file, and stylesheet."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [malli.core :as m]
            [malli.error :as me]))

(def colour-keys [:bg :surface :line :text :muted :accent :on-accent :bad :warn :good])

(def ^:private Colour
  [:re {:error/message "must be a colour like #rgb or #rrggbb"}
   #"\A#([0-9a-fA-F]{3}|[0-9a-fA-F]{6})\z"])

(def ^:private Palette
  (into [:map {:closed true}
         [:logo {:optional true}
          [:re {:error/message "must name an .svg or .png file"} #"(?i)\.(svg|png)\z"]]]
        (for [k colour-keys] [k {:optional true} Colour])))

(def Theme
  [:map {:closed true}
   [:name {:optional true} [:string {:min 1 :max 80}]]
   [:light {:optional true} Palette]
   [:dark {:optional true} Palette]])

(def ^:private logo-types {"svg" "image/svg+xml" "png" "image/png"})

(defn- invalid
  [source message data]
  (ex-info (str "Invalid theme file " source ": " message) (assoc data :file source)))

(defn- read-theme
  "The contents of source, validated."
  [source]
  (let [data (try (edn/read-string (slurp source))
                  (catch Exception e (throw (invalid (str source) (ex-message e) {}))))]
    (when-let [explained (m/explain Theme data)]
      (throw (invalid (str source)
                      (str/join "; " (for [{:keys [in] :as error} (:errors explained)]
                                       (str (pr-str in) " " (me/error-message error))))
                      {:paths (mapv :in (:errors explained))})))
    data))

(defn- read-logo
  [^java.io.File theme-file mode logo]
  (let [path (io/file logo)
        file (io/file (.getParentFile (.getAbsoluteFile theme-file)) logo)]
    (when (or (.isAbsolute path) (not (.isFile file)))
      (throw (invalid (str theme-file)
                      (str (pr-str [mode :logo]) " " (pr-str logo)
                           " is not a file relative to the theme file")
                      {:paths [[mode :logo]]})))
    {:type (logo-types (str/lower-case (subs logo (inc (str/last-index-of logo ".")))))
     :bytes (with-open [in (io/input-stream file)] (.readAllBytes in))}))

(defn load-theme
  "{:name :light :dark :logos {mode {:type :bytes}}}: file (default WF_UI_THEME) merged over the
   built-in ui.edn. Throws ex-info on an invalid file or a missing logo."
  ([] (load-theme (System/getenv "WF_UI_THEME")))
  ([file]
   (let [built-in (read-theme (io/resource "wf/ui/ui.edn"))
         f (some-> file io/file)
         _ (when (and f (not (.isFile f)))
             (throw (invalid file "not found" {})))
         override (if f (read-theme f) {})]
     (-> (merge-with (fn [a b] (if (map? a) (merge a b) b)) built-in override)
         (assoc :logos (into {} (for [mode [:light :dark]
                                      :let [logo (get-in override [mode :logo])]
                                      :when logo]
                                  [mode (read-logo f mode logo)])))))))

(defn- properties
  [scheme palette]
  (str "color-scheme: " (name scheme) "; "
       (str/join " " (for [k colour-keys] (str "--" (name k) ": " (get palette k) ";")))))

(defn stylesheet
  [{:keys [light dark]}]
  (str ":root { " (properties :light light) " }\n"
       ":root[data-theme=\"dark\"] { " (properties :dark dark) " }\n"
       "@media (prefers-color-scheme: dark) {\n"
       "  :root:not([data-theme=\"light\"]) { " (properties :dark dark) " }\n"
       "}\n"))
