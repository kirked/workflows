;   Copyright (c) Doug Kirk. All rights reserved.
;   The use and distribution terms for this software are covered by the
;   Eclipse Public License 2.0 (https://www.eclipse.org/legal/epl-2.0/)
;   which can be found in the file LICENSE at the root of this distribution.
;   By using this software in any fashion, you are agreeing to be bound by
;   the terms of this license.
;   You must not remove this notice, or any other, from this software.

(ns hooks.macros
  "Test macros that bind symbols named in their first vector."
  (:require
   [clj-kondo.hooks-api :as api]))

(defn- opaque
  "A value of unknown type."
  []
  (api/list-node [(api/token-node 'deref)
                   (api/list-node [(api/token-node 'atom) (api/token-node 0)])]))

(defn- rewrite
  "(m [a b c] body) as (let [<bound> <opaque>] <others> body)."
  [node bound?]
  (let [[_ v & body] (:children node)
        items (map-indexed vector (:children v))
        bindings (for [[i n] items :when (bound? i)] [n (opaque)])
        others (for [[i n] items :when (not (bound? i))] n)]
    {:node (api/list-node
            (list* (api/token-node 'let)
                   (api/vector-node (vec (mapcat identity bindings)))
                   (concat others body)))}))

(defn bind-first
  "[sym expr ...]"
  [{:keys [node]}]
  (rewrite node #{0}))

(defn bind-first-and-third
  "[sym expr sym]"
  [{:keys [node]}]
  (rewrite node #{0 2}))

(defn bind-argument
  "(m sym & body)"
  [{:keys [node]}]
  (let [[_ sym & body] (:children node)]
    {:node (api/list-node
            (list* (api/token-node 'let)
                   (api/vector-node [sym (opaque)])
                   body))}))
