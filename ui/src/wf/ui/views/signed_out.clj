;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.signed-out
  "Shown after signing out."
  (:require [wf.ui.render.layout :as layout]))

(defn page
  "away: the provider's sign-out address, which the page goes on to; nil once done."
  [ctx away]
  {:title "Signed out"
   :refresh away
   :content (list [:h1 "Signed out"]
                  (if away
                    [:p [:a {:href away} "Finish signing out at the identity provider"]]
                    [:p [:a {:href (layout/url ctx "/")} "Sign in again"]]))})
