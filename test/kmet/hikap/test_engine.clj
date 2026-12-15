(ns kmet.hikap.test-engine
  "Backend-independent engine regression suite over the fake backend —
   reconciliation, refs, tracked bodies, with-let lifecycle, aliases and
   compute. TUI/Tk integration tests stay in their own packages."
  (:require [clojure.test :as t]
            [kmet.hikap.core :as engine]
            [kmet.hikap.alias :as alias]
            [kmet.hikap.component :as component :refer [with-let]]
            [kmet.hikap.test-support :as ts]
            [kmet.reakt.core :as reakt]))

(alias/defalias test-chip
  "A test alias."
  [_attrs _children]
  [:text {:text "chip"}])

(def backend ts/backend)

(t/use-fixtures :each
  (fn [f]
    (let [snapshot (alias/registered)]
      (engine/reset-counters!)
      (try
        (f)
        (finally
          (alias/reset-registry!)
          (doseq [[k v] snapshot] (alias/register! k v))
          (engine/reset-counters!))))))

;; ─── parse / render basics ─────────────────────────────────────────────────

(t/deftest strings-and-nil-children-render-in-order
  (let [root (engine/root backend (fn [_] [:box {} "a" nil "b"]))]
    (t/is (= ["BOX[TEXT:a,TEXT:b]"] (engine/render backend root 40)))))

(t/deftest foreign-records-pass-through-and-are-never-disposed
  (let [foreign (ts/make-comp :foreign {:v 1})
        shown (atom true)
        root (engine/root backend (fn [_] [:box {} (when @shown foreign)]))]
    (t/is (= ["BOX[COMP::foreign]"] (engine/render backend root 40)))
    (let [box (:c (first @(:kids root)))]
      (t/is (identical? foreign (first @(:children-atom box)))))
    (reset! shown false)
    (engine/render backend root 40)
    (let [box (:c (first @(:kids root)))]
      (t/is (empty? @(:children-atom box)))
      (t/is (false? (ts/disposed? foreign))))))

;; ─── reconciliation / identity ─────────────────────────────────────────────

(t/deftest nested-keyed-reorder-reuses-identities
  (let [kids (atom [])
        k1 (engine/reconcile! backend kids
                              [:box {}
                               [:text {:key :a :text "a"}]
                               [:text {:key :b :text "b"}]])
        box (:c (first k1))
        [a1 b1] @(:children-atom box)]
    (engine/reconcile! backend kids
                       [:box {}
                        [:text {:key :b :text "b"}]
                        [:text {:key :a :text "a"}]])
    (let [[b2 a2] @(:children-atom box)]
      (t/is (identical? a1 a2))
      (t/is (identical? b1 b2)))))

(t/deftest metadata-key-and-props-key-precedence
  (let [kids (atom [])
        k1 (engine/reconcile! backend kids
                              (with-meta [:text {:text "a"}] {:key :meta}))
        c1 (:c (first k1))
        k2 (engine/reconcile! backend kids
                              (with-meta [:text {:text "a"}] {:key :meta}))]
    (t/is (identical? c1 (:c (first k2))))
    (let [k3 (engine/reconcile! backend kids
                                (with-meta [:text {:key :meta :text "a"}]
                                  {:key :other}))]
      (t/is (identical? c1 (:c (first k3))) "props :key wins over metadata"))))

(t/deftest unchanged-tree-skips-re-diff
  (let [root (engine/root backend (fn [_] [:box {} [:text {:text "x"}]]))]
    (engine/render backend root 40)
    (let [box1 (:c (first @(:kids root)))]
      (engine/reset-counters!)
      (engine/render backend root 40)
      (t/is (pos? (:skips (engine/counters))))
      (t/is (identical? box1 (:c (first @(:kids root))))))))

(t/deftest changed-child-keeps-sibling-identity
  (let [label (atom "a")
        root (engine/root backend
                          (fn [_]
                            [:box {}
                             [:text {:key :keep :text "keep"}]
                             [:text {:key :chg :text @label}]]))]
    (engine/render backend root 40)
    (let [box (:c (first @(:kids root)))
          [keep1 _] @(:children-atom box)]
      (reset! label "b")
      (engine/render backend root 40)
      (let [[keep2 changed2] @(:children-atom box)]
        (t/is (identical? keep1 keep2))
        (t/is (= "TEXT:b" (engine/render backend changed2 40)))))))

(t/deftest leaf-props-reuse-or-rebuild
  (let [kids (atom [])
        c1 (:c (first (engine/reconcile! backend kids [:text {:key :k :text "a"}])))
        c2 (:c (first (engine/reconcile! backend kids [:text {:key :k :text "a"}])))]
    (t/is (identical? c1 c2))
    (let [c3 (:c (first (engine/reconcile! backend kids [:text {:key :k :text "b"}])))]
      (t/is (not (identical? c1 c3)))
      (t/is (ts/disposed? c1))
      (t/is (= "TEXT:b" (engine/render backend c3 40))))))

;; ─── refs ──────────────────────────────────────────────────────────────────

(t/deftest refs-survive-key-remount-and-clear-on-removal
  (let [k (atom 1)
        shown (atom true)
        r (engine/ref)
        root (engine/root backend
                          (fn [_]
                            [:box {}
                             (when @shown [:text {:key @k :ref r :text "a"}])]))]
    (engine/render backend root 40)
    (let [box (:c (first @(:kids root)))
          c1 (first @(:children-atom box))]
      (t/is (identical? c1 @r))
      (reset! k 2)
      (engine/render backend root 40)
      (let [c2 (first @(:children-atom box))]
        (t/is (not (identical? c1 c2)))
        (t/is (ts/disposed? c1))
        (t/is (identical? c2 @r)) "old ref exit must not clear the remount's handle")
      (reset! shown false)
      (engine/render backend root 40)
      (t/is (nil? @r))
      (t/is (empty? @(:children-atom box))))))

(t/deftest ref-handle-clears-when-element-is-abandoned
  (let [show (atom true)
        r (engine/ref)
        root (engine/root backend
                          (fn [_] [:box {} (when @show [:text {:ref r :text "a"}])]))]
    (engine/render backend root 40)
    (t/is (some? @r))
    (reset! show false)
    (engine/render backend root 40)
    (t/is (nil? @r))))

;; ─── tracked bodies / lifecycle ────────────────────────────────────────────

(t/deftest tracked-bodies-memoize-until-deps-change
  (let [s (atom 1)
        root (engine/root backend
                          (fn [_]
                            [:text {:text (str (reakt/tracked-deref s))}]))]
    (engine/reset-counters!)
    (t/is (= ["TEXT:1"] (engine/render backend root 40)))
    (t/is (= 1 (:bodies-run (engine/counters))))
    (t/is (= ["TEXT:1"] (engine/render backend root 40)))
    (t/is (= 1 (:bodies-run (engine/counters))) "cache hit skipped the body")
    (t/is (= 1 (:bodies-skipped (engine/counters))))
    (reset! s 2)
    (t/is (= ["TEXT:2"] (engine/render backend root 40)))
    (t/is (= 2 (:bodies-run (engine/counters))))))

(t/deftest dep-change-wakes-registered-frame-hook
  (let [s (atom 0)
        fired (atom 0)
        root (engine/root backend
                          (fn [_]
                            [:text {:text (str (reakt/tracked-deref s))}]))]
    (engine/render backend root 40)
    (component/register-frame-hook! ::wake #(swap! fired inc))
    (try
      (reset! s 1)
      (t/is (= 1 @fired) "a dep change schedules a frame synchronously")
      (engine/render backend root 40)
      (t/is (= 1 @fired) "rendering an idle reaction does not poke the hook")
      (finally
        (component/unregister-frame-hook! ::wake)))))

(t/deftest props-only-bodies-rederive-every-pass
  (let [root (engine/root backend (fn [_] [:text {:text "x"}]))]
    (engine/reset-counters!)
    (engine/render backend root 40)
    (engine/render backend root 40)
    (t/is (= 2 (:bodies-run (engine/counters))))
    (t/is (zero? (:bodies-skipped (engine/counters))))))

(t/deftest with-let-initializes-once-and-cleans-on-dispose
  (let [inits (atom 0)
        cleanups (atom 0)
        root (engine/root backend
                          (fn [_]
                            (with-let [_ (swap! inits inc)]
                              [:text {:text (str "v" @inits)}]
                              (finally (swap! cleanups inc)))))]
    (t/is (= ["TEXT:v1"] (engine/render backend root 40)))
    (engine/render backend root 40)
    (t/is (= 1 @inits))
    (t/is (zero? @cleanups))
    (engine/dispose-component root)
    (t/is (= 1 @cleanups))))

(t/deftest component-fn-receives-children
  (let [cf (engine/make-component-fn
            backend
            (fn [props children]
              [:text {:text (str (:label props) ":" (count children))}])
            [[:text {:text "kid"}]])]
    (reset! (:props cf) {:label "x"})
    (t/is (= ["TEXT:x:1"] (engine/render-component cf 40)))))

(t/deftest dispose-component-once-disposes-child-once
  (let [root (engine/root backend [:box {} [:text {:text "x"}]])]
    (engine/render backend root 40)
    (let [child (:c (first @(:kids root)))]
      (engine/dispose-component root)
      (engine/dispose-component root)
      (t/is (ts/disposed? child))
      (t/is (empty? @(:kids root))))))

;; ─── aliases ───────────────────────────────────────────────────────────────

(t/deftest alias-attrs-and-flat-children-delivery
  (let [seen (atom nil)]
    (alias/register! :test/inspect
                     (fn [attrs children]
                       (reset! seen [attrs children])
                       [:text {:text "ok"}]))
    (let [c (engine/compile-element
             backend
             [:test/inspect {:label "x"}
              [:text {:text "a"}]
              (list nil [:text {:text "b"}])])]
      (t/is (= ["TEXT:ok"] (engine/render backend c 40)))
      (t/is (= {:label "x"} (first @seen)))
      (t/is (= 2 (count (second @seen))))
      (t/is (every? #(and (vector? %) (= :text (first %))) (second @seen))))))

(t/deftest alias-pseudo-props-and-ref
  (let [seen (atom nil)
        r (engine/ref)]
    (alias/register! :test/ref-alias
                     (fn [attrs children]
                       (reset! seen attrs)
                       (first children)))
    (let [c (engine/compile-element
             backend
             [:test/ref-alias {:label "x" :key :k :ref r}
              [:text {:text "a"}]])]
      (t/is (= ["TEXT:a"] (engine/render backend c 40)))
      (t/is (= {:label "x"} @seen))
      (t/is (identical? c @r))
      (engine/dispose-tree! backend c)
      (t/is (nil? @r)))))

(t/deftest alias-keyed-reuse-refreshes-children
  (alias/register! :test/pick (fn [_ children] (first children)))
  (let [kids (atom [])
        c1 (:c (first (engine/reconcile!
                       backend kids
                       [:test/pick {:key :k} [:text {:text "a"}]])))]
    (t/is (= ["TEXT:a"] (engine/render backend c1 40)))
    (let [c2 (:c (first (engine/reconcile!
                         backend kids
                         [:test/pick {:key :k} [:text {:text "b"}]])))]
      (t/is (identical? c1 c2) "keyed alias keeps its wrapper")
      (t/is (= ["TEXT:b"] (engine/render backend c2 40))))))

(t/deftest alias-body-tracks-and-runs-with-let-cleanup
  (let [a (atom 1)
        inits (atom 0)
        cleanups (atom 0)]
    (alias/register! :test/reactive-alias
                     (fn [_ _]
                       (with-let [_ (swap! inits inc)]
                         [:text {:text (str "v" (reakt/tracked-deref a))}]
                         (finally (swap! cleanups inc)))))
    (let [c (engine/compile-element backend [:test/reactive-alias {}])]
      (t/is (= ["TEXT:v1"] (engine/render backend c 40)))
      (reset! a 2)
      (t/is (= ["TEXT:v2"] (engine/render backend c 40)))
      (t/is (= 1 @inits))
      (engine/dispose-tree! backend c)
      (t/is (= 1 @cleanups)))))

(t/deftest alias-registration-resolves-at-body-time
  (let [cell (atom 1)
        f1 (fn [_ _] [:text {:text (str "one" (reakt/tracked-deref cell))}])
        f2 (fn [_ _] [:text {:text (str "two" (reakt/tracked-deref cell))}])]
    (alias/register! :test/swap-alias f1)
    (let [c (engine/compile-element backend [:test/swap-alias {}])]
      (t/is (= ["TEXT:one1"] (engine/render backend c 40)))
      (alias/register! :test/swap-alias f2)
      (t/is (= ["TEXT:one1"] (engine/render backend c 40)) "cached until next run")
      (reset! cell 2)
      (t/is (= ["TEXT:two2"] (engine/render backend c 40)))
      (alias/unregister! :test/swap-alias f2)
      (reset! cell 3)
      (t/is (thrown? clojure.lang.ExceptionInfo
                     (engine/render backend c 40))))))

(t/deftest defalias-defines-keyword-var-and-renders
  (t/is (= :kmet.hikap.test-engine/test-chip test-chip))
  (t/is (= ["TEXT:chip"]
           (engine/render backend (engine/compile-element backend [test-chip {}]) 40))))

;; ─── compute ───────────────────────────────────────────────────────────────

(t/deftest compute-derived-ref-and-equal-write
  (let [a (atom 1)
        runs (atom 0)
        c (engine/compute [a] (fn [v] (swap! runs inc) (* v 2)))]
    (try
      (t/is (= 2 @c))
      (t/is (= 1 @runs))
      (reset! a 1)
      (t/is (= 2 @c))
      (t/is (= 1 @runs) "equal write is silent")
      (reset! a 2)
      (t/is (= 4 @c))
      (t/is (= 2 @runs))
      (finally (reakt/dispose! c)))))

(t/deftest compute-discovers-tracked-reads-and-disposes-with-store
  (let [s (component/new-store)
        a (atom 1)
        b (atom 10)
        made (atom nil)]
    (component/with-store s
      (component/begin-pass! s)
      (reset! made (engine/compute [a] (fn [v] (+ v (reakt/tracked-deref b))))))
    (try
      (t/is (= 11 @@made))
      (reset! b 20)
      (t/is (= 21 @@made) "unlisted tracked read participates")
      (finally
        (component/destroy-store! s)
        (t/is (= :disposed (:state (reakt/reaction-state @made))))))))
