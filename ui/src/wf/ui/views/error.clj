;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns wf.ui.views.error
  "Failures shown inside the layout.")

(def ^:private messages
  {400 ["Bad request" "The request could not be understood."]
   401 ["Not signed in" "Sign in to continue."]
   403 ["Not allowed" "You may not do this."]
   404 ["Page not found" "There is nothing at this address."]
   405 ["Method not allowed" "This address does not accept that request."]
   409 ["Not possible now" "Something changed; reload and try again."]
   413 ["Too large" "The request is too large."]
   500 ["Something went wrong" "The page could not be shown. The server log has the details."]
   503 ["Unavailable" "A service this page needs is not answering. Try again shortly."]})

(defn page
  "text replaces the usual explanation; sign-in adds a link there."
  ([status] (page status nil))
  ([status text] (page status text nil))
  ([status text sign-in]
   (let [[title usual] (messages status)]
     {:status status
      :title title
      :content (list [:h1 title]
                     [:p (or text usual)]
                     (when sign-in [:p [:a {:href sign-in} "Sign in"]]))})))

(defn from-api
  "The page for a failed api response; the core's own message for 401 to 409."
  [{:keys [error message]}]
  (case error
    :unauthenticated (page 401 "The server did not accept your sign-in.")
    :invalid (page 400 message)
    :forbidden (page 403 message)
    :not-found (page 404 message)
    :conflict (page 409 message)
    (:unavailable :unreachable) (page 503)
    (page 500)))
