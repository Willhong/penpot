;; This Source Code Form is subject to the terms of the Mozilla Public
;; License, v. 2.0. If a copy of the MPL was not distributed with this
;; file, You can obtain one at http://mozilla.org/MPL/2.0/.
;;
;; Copyright (c) KALEIDOS SUBSIDIARY SL

(ns app.plugins
  "RPC for plugins runtime."
  (:require
   ["@penpot/plugins-runtime" :as runtime]
   [app.config :as cf]
   [app.main.data.event :as ev]
   [app.main.errors :as errors]
   [app.main.features :as features]
   [app.main.store :as st]
   [app.plugins.api :as api]
   [app.plugins.public-utils]
   [app.plugins.register :as preg]
   ;; connects the proxies that would otherwise require each other
   [app.plugins.wiring]
   [app.util.globals :as ug]
   [beicon.v2.core :as rx]
   [potok.v2.core :as ptk]))

(defn- runtime-available?
  []
  (fn? (unchecked-get ug/global "ɵloadPlugin")))

(defn init-plugins-runtime
  []
  (runtime/initPluginsRuntime (fn [plugin-id] (api/create-context plugin-id))
                              #js {:resourceCacheTag cf/compiled-version-tag})
  ;; Signal even when the runtime failed to start: MCP initialization waits
  ;; for this promise and would otherwise hang forever.
  (preg/signal-runtime-ready)
  (runtime-available?))

(defn- runtime-unavailable-event
  []
  (ev/event {::ev/name "plugins-runtime-unavailable"
             :message (some-> (runtime/getPluginsRuntimeError) .-message)}))

(defn initialize
  []
  (ptk/reify ::initialize
    ptk/WatchEvent
    (watch [_ _ stream]
      (set! errors/is-plugin-error? runtime/isPluginError)

      (->> stream
           (rx/filter (ptk/type? ::features/initialize))
           (rx/observe-on :async)
           (rx/filter #(features/active-feature? @st/state "plugins/runtime"))
           (rx/take 1)
           (rx/map (fn [_]
                     (when-not (init-plugins-runtime)
                       (runtime-unavailable-event))))
           (rx/filter some?)))))
