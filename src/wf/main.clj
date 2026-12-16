(ns wf.main
  "AOT entry point for the uberjar."
  (:require [wf.system :as system])
  (:gen-class))

(defn -main [& args]
  (system/main args))
