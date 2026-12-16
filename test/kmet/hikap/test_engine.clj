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

(t/deftest child-normalization
  (let [root (engine/root
              backend
              (fn [_]
                [:box {}
                 "a" nil "b"
                 (list "c" "d")
                 (map (fn [x] [:text {:text x}]) ["e" "f"])]))]
    (t/is (= ["BOX[TEXT:a,TEXT:b,TEXT:c,TEXT:d,TEXT:e,TEXT:f]"]
             (engine/render backend root 40)))))

(t/deftest foreign-records-pass-through-and-are-never-disposed
  (let [foreign (ts/make-comp :foreign {:v 1})
        shown (atom true)
        root (engine/root backend (fn [_] [:box {} (when @shown foreign)]))]
    (t/is (identical? foreign (engine/compile-element backend foreign)))
    (t/is (identical? foreign (engine/compile-tree backend foreign)))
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
      (t/is (= 1 (:skips (engine/counters))))
      (t/is (zero? (:reuses (engine/counters))))
      (t/is (zero? (:constructs (engine/counters))))
      (t/is (zero? (:disposals (engine/counters))))
      (t/is (= 1 (:bodies-run (engine/counters))))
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

(t/deftest host-pseudo-props-are-stripped
  (let [r (engine/ref)
        c (engine/compile-element backend [:text {:key 7 :ref r :text "hi"}])]
    (t/is (= "TEXT:hi" (engine/render backend c 40)))
    (t/is (= {:text "hi"} (ts/comp-props c)))
    (t/is (identical? c @r))))

(t/deftest fn-heads-run-with-props
  (let [state (atom "live")
        status (fn [props] [:text {:text (str (:label props) ": " @state)}])
        c (engine/compile-element backend [status {:label "s"}])]
    (t/is (= ["TEXT:s: live"] (engine/render backend c 40)))
    (reset! state "changed")
    (t/is (= ["TEXT:s: changed"] (engine/render backend c 40)))))

(t/deftest invalid-child-nodes-and-unknown-tags
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (engine/compile-tree backend [:box {} :foo])))
  (t/is (thrown? clojure.lang.ExceptionInfo
                 (engine/compile-tree backend [:box {} [[:text {:text "a"}]]])))
  (let [e (try (engine/compile-element backend [:nope "x"]) nil
               (catch clojure.lang.ExceptionInfo ex ex))]
    (t/is (some? e))
    (t/is (re-find #"unknown tag :nope" (ex-message e)))
    (t/is (re-find #":text" (ex-message e)) "lists known tags")))

(t/deftest materialize-ref-compiles-dynamic-tree
  (let [r (engine/ref)
        present? (atom false)
        c (engine/make-component-fn
           backend
           (fn [_]
             (if (reakt/tracked-deref present?)
               [:box {} [:text {:ref r :text "x"}]]
               [:box {} [:text {:text "no"}]])))]
    (t/is (nil? (engine/materialize-ref! backend c r 40)))
    (reset! present? true)
    (t/is (some? (engine/materialize-ref! backend c r 40)))
    (t/is (some? @r))))

(t/deftest root-untracked-fn-rederives
  (let [state (atom "v1")
        r (engine/root backend (fn [_] [:text {:text @state}]))]
    (t/is (= ["TEXT:v1"] (engine/render backend r 40)))
    (reset! state "v2")
    (t/is (= ["TEXT:v2"] (engine/render backend r 40)))))

(t/deftest keyed-prepend-reuses-siblings
  (let [kids (atom [])
        k1 (engine/reconcile! backend kids
                              [:box {}
                               [:text {:key 1 :text "one"}]
                               [:text {:key 2 :text "two"}]])
        box (:c (first k1))
        [one two] @(:children-atom box)]
    (engine/reconcile! backend kids
                       [:box {}
                        [:text {:key 0 :text "zero"}]
                        [:text {:key 1 :text "one"}]
                        [:text {:key 2 :text "two"}]])
    (let [[_ one2 two2] @(:children-atom box)]
      (t/is (identical? one one2))
      (t/is (identical? two two2)))))

(t/deftest unkeyed-siblings-reuse-in-order
  (let [refs (mapv (fn [_] (engine/ref)) (range 4))
        kids (atom [])
        k1 (engine/reconcile!
            backend kids
            [:box {}
             (map-indexed (fn [i _]
                            [:text {:ref (refs i) :text (str "r" i)}])
                          (range 4))])
        _box (:c (first k1))
        live (mapv deref refs)]
    (engine/reset-counters!)
    (engine/reconcile! backend kids
                       [:box {}
                        (map-indexed (fn [i _]
                                       [:text {:ref (refs i) :text (str "r" i)}])
                                     (range 4))])
    (t/is (zero? (:constructs (engine/counters))))
    (t/is (zero? (:disposals (engine/counters))))
    (engine/reconcile! backend kids
                       [:box {}
                        (map-indexed (fn [i _]
                                       [:text {:ref (refs i) :text (str "r" i)}])
                                     (range 2))])
    (t/is (identical? (nth live 0) (deref (refs 0))))
    (t/is (identical? (nth live 1) (deref (refs 1))))
    (t/is (nil? (deref (refs 2))))
    (t/is (nil? (deref (refs 3))))))

(t/deftest metadata-keys-reuse-and-detect-duplicates
  (let [refs {0 (engine/ref) 1 (engine/ref)}
        ids (atom [1])
        root (engine/root
              backend
              (fn [_]
                [:box {}
                 (map (fn [id]
                        (with-meta [:text {:ref (refs id) :text (str "m" id)}]
                          {:key id}))
                      @ids)]))]
    (engine/render backend root 40)
    (let [one (deref (refs 1))]
      (reset! ids [0 1])
      (engine/render backend root 40)
      (t/is (identical? one (deref (refs 1))))
      (t/is (some? (deref (refs 0)))))
    (t/is (thrown? clojure.lang.ExceptionInfo
                   (engine/compile-tree
                    backend
                    [:box {}
                     (with-meta [:text {:text "1"}] {:key :a})
                     (with-meta [:text {:text "2"}] {:key :a})])))))

(t/deftest metadata-key-change-defeats-skip
  (let [k (atom 0)
        root (engine/root backend
                          (fn [_] (with-meta [:text {:text "same"}] {:key @k})))]
    (engine/render backend root 40)
    (let [c1 (:c (first @(:kids root)))]
      (swap! k inc)
      (engine/render backend root 40)
      (t/is (not (identical? c1 (:c (first @(:kids root))))))
      (t/is (ts/disposed? c1)))))

(t/deftest metadata-keyed-fn-reorder-keeps-instances
  (let [inits (atom [])
        kid (fn [{:keys [id]}]
              (with-let [_ (swap! inits conj id)]
                [:text {:text (str "k" (name id))}]))
        ids (atom [:b :a])
        root (engine/root
              backend
              (fn [_]
                (map (fn [id] (with-meta [kid {:id id}] {:key id})) @ids)))]
    (engine/render backend root 40)
    (t/is (= #{:a :b} (set @inits)))
    (swap! ids (fn [v] (vec (reverse v))))
    (engine/render backend root 40)
    (t/is (= 2 (count @inits)))))

(t/deftest ref-handles-swapped-between-elements
  (let [r1 (engine/ref)
        r2 (engine/ref)
        swapped (atom false)
        root (engine/root
              backend
              (fn [_]
                (let [s @swapped]
                  [:box {}
                   [:text {:key :a :ref (if s r2 r1) :text "A"}]
                   [:text {:key :b :ref (if s r1 r2) :text "B"}]])))]
    (engine/render backend root 40)
    (let [a1 @r1
          b1 @r2]
      (t/is (and (some? a1) (some? b1)))
      (reset! swapped true)
      (engine/render backend root 40)
      (t/is (identical? @r1 b1))
      (t/is (identical? @r2 a1)))))

(t/deftest replaced-ref-handles-clear-old-and-new-survives
  (let [r1 (engine/ref)
        r2 (engine/ref)
        n (atom 0)
        root (engine/root backend
                          (fn [_] [:text {:ref (if (even? @n) r1 r2) :text "x"}]))]
    (engine/render backend root 40)
    (t/is (some? @r1))
    (t/is (nil? @r2))
    (reset! n 1)
    (engine/render backend root 40)
    (t/is (nil? @r1))
    (t/is (some? @r2))
    (engine/render backend root 40)
    (t/is (some? @r2))))

(t/deftest skipped-subtree-still-updates-tracked-fn-child
  (let [s (atom "a")
        kid (fn [_] [:text {:text (reakt/tracked-deref s)}])
        root (engine/root backend (fn [_] [kid {}]))]
    (t/is (= [["TEXT:a"]] (engine/render backend root 40)))
    (engine/reset-counters!)
    (reset! s "b")
    (t/is (= [["TEXT:b"]] (engine/render backend root 40)))
    (t/is (= 1 (:skips (engine/counters))))))

(t/deftest string-children-survive-and-update
  (let [txt (atom "hello")
        root (engine/root
              backend
              (fn [_]
                [:box {}
                 "static"
                 (when-some [t @txt] [:text {:text t}])
                 (str "count-" (count @txt))]))]
    (t/is (= ["BOX[TEXT:static,TEXT:hello,TEXT:count-5]"]
             (engine/render backend root 40)))
    (reset! txt "hi!")
    (t/is (= ["BOX[TEXT:static,TEXT:hi!,TEXT:count-3]"]
             (engine/render backend root 40)))))

(t/deftest keyed-kind-switch-remounts
  (let [sw (atom false)
        disposed (atom false)
        myfn (fn [_]
               (with-let [] (finally (reset! disposed true)))
               [:text {:text "FN"}])
        root (engine/root backend
                          (fn [_]
                            (if @sw
                              [:text {:key :k :text "BOX"}]
                              [myfn {:key :k}])))]
    (t/is (= [["TEXT:FN"]] (engine/render backend root 40)))
    (reset! sw true)
    (t/is (= ["TEXT:BOX"] (engine/render backend root 40)))
    (t/is @disposed)
    (reset! sw false)
    (t/is (= [["TEXT:FN"]] (engine/render backend root 40)))))

(t/deftest keyed-fn-instances-keep-separate-with-let-state
  (let [root (engine/root
              backend
              (fn [_]
                (list
                 [(fn [{:keys [n]}]
                    (with-let [hits (atom 0)]
                      (swap! hits inc)
                      [:text {:text (str n "=" @hits)}]))
                  {:key :a :n "a"}]
                 [(fn [{:keys [n]}]
                    (with-let [hits (atom 0)]
                      (swap! hits inc)
                      [:text {:text (str n "=" @hits)}]))
                  {:key :b :n "b"}])))]
    (engine/render backend root 20)
    (engine/render backend root 20)
    (t/is (= [["TEXT:a=3"] ["TEXT:b=3"]]
             (engine/render backend root 20)))))

(t/deftest mid-run-invalidation-converges-with-with-let
  (let [log (atom [])
        src (atom 0)
        root (engine/root
              backend
              (fn [_]
                (with-let [_ (swap! log conj :init)]
                  (reakt/tracked-deref src)
                  (when (zero? @src) (reset! src 1))
                  [:text {:text "x"}])))]
    (t/is (= ["TEXT:x"] (engine/render backend root 20)))
    (t/is (= [:init] @log))))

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

(t/deftest compute-helper-tracked-deref-discovers-dep
  (let [a (atom 1)
        b (atom 10)
        read-b (fn [] (reakt/tracked-deref b))
        c (engine/compute [a] (fn [v] (+ v (read-b))))]
    (try
      (t/is (= 11 @c))
      (reset! b 20)
      (t/is (= 21 @c) "helper tracked-deref joins discovered deps")
      (finally (reakt/dispose! c)))))

(t/deftest compute-discovers-tracked-reads-and-disposes-with-store
  (let [s (component/new-store)
        a (atom 1)
        b (atom 10)
        made (atom nil)]
    (component/with-store s
      (component/begin-pass! s)
      (reset! made (component/fetch-local
                    'made
                    (fn [] (engine/compute [a] (fn [v] (+ v (reakt/tracked-deref b))))))))
    (try
      (t/is (= 11 @@made))
      (reset! b 20)
      (t/is (= 21 @@made) "unlisted tracked read participates")
      (finally
        (component/destroy-store! s)
        (t/is (= :disposed (:state (reakt/reaction-state @made))))))))

(t/deftest compute-outside-with-let-initializer-throws
  (let [s (component/new-store)
        a (atom 1)]
    (try
      (component/with-store s
        (component/begin-pass! s)
        (t/is (thrown? clojure.lang.ExceptionInfo (engine/compute [a] inc))))
      (finally (component/destroy-store! s)))))
