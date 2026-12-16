# hikap

Toolkit-agnostic hiccup component engine and component runtime, built on the
standalone reakt reactive engine. The engine knows no toolkit: a host package
supplies a backend map (TUI lines live in `kmet.tui.hikap`, Tk widgets in
`kmet.tk.core`).

## Quick start

```clojure
(require '[kmet.hikap.core :as engine])

;; A backend is a map (see Backend contract below). Host packages provide one;
;; tests can use `kmet.hikap.test-support/backend`.
(def compiled (engine/compile-tree backend [:box {} [:text "hi"]]))
(engine/render backend compiled 40)
(engine/dispose-tree! backend compiled)

;; Or mount a live component: a tree, a sequence of roots, or a bare fn.
(def root (engine/root backend
                       (fn [props] [:text {:text (str "hi " (:name props))}])))
(reset! (:props root) {:name "kmet"})      ;; props re-applied on the next pass
(engine/dispose-component root)
```

`compile-element` compiles one node, `compile-tree` one element or a sequence
of roots, `reconcile!` diffs a tree against a `kids-atom` (the per-component
children pool), and `dispose-tree!` disposes every DSL-owned component in a
compiled result. Foreign components are never disposed by these calls.

## Trees

Trees are plain data:

```clojure
[:box {:padding-x 1}
 [:text "hi"]
 (when-let [s @status] [:status-line s])   ;; nil → skipped
 existing-component                        ;; foreign component passes through
 ;; seqs splice as children — key spliced rows so prepends reuse siblings
 (map (fn [m] ^{:key (:id m)} [:text (:content m)]) msgs)]
```

- **Host tags** are keywords declared by the backend's closed `:tags` table.
  A declared qualified tag (for example `:tk/frame`) is a host tag and wins
  over aliases.
- **Fn heads** (`[status-area {:mode :normal}]`) become `ComponentFn`
  components: their body runs inside a reaction (see Fn components).
- **Qualified keywords not declared as host tags** resolve through the alias
  registry (see Aliases).
- **Props map is optional** — `[:v-stack child…]` compiles with `{}`; the map
  slot is only needed when props exist (`:key`, `:ref`, options). A tag's
  `:primary` spec lets a bare first child fill that prop even without a props
  map.
- **Keys** can be written as a `:key` prop or element metadata
  (`^{:key id} [:text …]`); the prop wins when both are present. Metadata on
  non-vector children is ignored.

Child normalization:

| child | result |
|---|---|
| `nil` | skipped (`when`/`if` support) |
| string | compiled through the backend's `:text-leaf` (for TUI, a zero-padding Text) |
| seq | spliced; each element treated as a child |
| record | foreign component — identity preserved, owned elsewhere, never disposed by the tree |
| value accepted by backend `:component?` | same as records (e.g. reified components) |
| stack-entry map `{:component c …}` | passed through inside a tag whose spec declares `:entries?`; rejected elsewhere |

Validation fails loudly: unknown tags throw (with a backend `:did-you-mean`
suggestion when supplied), unregistered aliases throw listing the registered
aliases, children on leaf tags throw, duplicate explicit sibling keys throw,
bare map children throw, stack-entry maps outside stack tags throw, keyword
children throw, and a bare `ref` handle in a primary value slot throws with a
hint to use a props map.

## Reconciliation

Reconciliation is one recursive keyed diff per component's direct children —
no whole-app vdom pass.

- **Matching:** explicit `:key` first (props or metadata); fallback is
  match-kind: host tag, alias keyword, fn value, record payload, or string.
- A keyed host tag or alias change remounts. A keyed fn component keeps its
  wrapper (and `with-let` state) and swaps its body fn, invalidating the
  cached reaction — a fresh inline closure each pass therefore re-runs that
  component; hoist fn components when memoization matters.
- Within a match-kind, unkeyed siblings are consumed in order (i-th desired ↔
  i-th previous through an O(1) bucket cursor): reuse is position-stable only
  by key. Reordering by key reuses stateful subtrees.
- Matched children get their props re-applied wholesale (equal props no-op);
  changed props re-apply or rebuild per the tag's `:apply` spec.
- Unmatched previous children are retired and, if DSL-owned, disposed
  (children-first).
- **Ownership** rides the `:dsl/meta` stamp: everything the DSL constructs
  carries it; foreign records/reified components never do and are never
  disposed by the tree.
- Before an owned container is disposed, its children are detached through
  the tag lens: owned descendants retire normally, foreign children are
  simply removed so a backend's dispose cascade cannot reach them. A full
  component dispose also clears its refs and retained child/tree state.
- **Unchanged subtrees skip re-parsing and re-diffing:** both `ComponentFn`
  (its last returned tree) and containers (their raw child nodes) keep the
  previous input; `unchanged-tree?` compares with `=` plus `^{:key}`
  metadata and returns the kept instances. This is a diff skip, never a
  render cache: items still render at the new width/context.
- **Duplicate explicit `:key`s among siblings throw** rather than silently
  losing a subtree.
- **`:apply`** (optional tag spec): when props change on a kept host
  instance, `:apply [component prev-props next-props]` patches it in place
  and returns truthy to keep it; falsy rebuilds. Containers never rebuild:
  their `:apply` must be total, and their children always reconcile in place
  through the tag's `:lens` (`:get`/`:put` raw children).
- Strings are display leaves: equal text reuses the instance; changed text
  rebuilds it.

## Refs — imperative escape hatch

```clojure
(def editor-ref (kmet.hikap.core/ref))

[:editor-container {:ref editor-ref}]

;; outside render bodies (handlers, effects):
(when-let [c @editor-ref] (use-component c))
```

- Create with `(kmet.hikap.core/ref)`; a `:ref` prop must be one of these
  handles (anything else is rejected at parse).
- Reconciliation fills the ref when the element is constructed and clears it
  when that element is disposed — or stops declaring that handle (replaced or
  dropped `:ref`), so abandoned handles never deref a live component.
- Clearing is guarded: a handle clears only while it still points at the
  element letting it go, so a keyed remount that fills the new instance
  before retiring the old, or a handle handed to another element, is safe.
- Deref only outside render bodies; nil until first construction. One ref per
  element instance.

## Fn components — `ComponentFn`

A plain fn used as a tag head (or passed to `root`) is wrapped in a
`ComponentFn`; its body runs inside a reakt reaction.

- Dependencies are auto-discovered at deref time via tracked reads
  (`tracked-deref`, computes, cursors, other reactions); re-runs are queued
  through the host scheduler and output notifies only when it changes by `=`.
  An idle UI runs zero bodies.
- Props and children are re-applied on reuse via atoms (equal resets no-op).
- A body reading **no tracked dependency** (only props/static/untracked reads)
  re-runs every pass — batched semantics, uncached, never stale. Bodies with
  at least one real tracked dep memoize until that dep changes.
- Raw `@atom` reads inside a fn body are untracked; use `tracked-deref` (or a
  compute/cursor) for reactive reads. `track!` is for record components (see
  Reactive render cache), not fn bodies.
- Equal re-derived output takes the unchanged-subtree skip.
- Dispose order is contractual: children first, then own cleanups.
- `with-let` gives fn components per-instance local state (see Lifecycle).
- **Granularity:** avoid one giant screen component reading all app state —
  every change re-runs the whole body and tracked reads of large collections
  pay an equality walk. Many small components reacting narrowly win.

## Mounting and compiled trees

- `(root backend tree-or-fn)` returns a mounted `ComponentFn` owning the
  tree; call `dispose-component` when it leaves. Bare fn = shorthand for
  `[fn {}]`; a sequence of elements mounts multiple roots.
- `(compile-tree backend tree)` compiles once for a hold-then-render lifetime;
  the holder must call `(dispose-tree! backend compiled)` on replacement/close
  so `with-let` cleanups and reactions unwind. Pure string leaves may be
  abandoned; reactive subtrees must be disposed.
- `(compile-element backend element)` compiles one node; `(render backend
  compiled ctx)` renders a compiled component/sequence through the backend.

## Aliases — named tag-level components

A vector whose head is a qualified keyword not declared by the backend
resolves through the process-global registry in `kmet.hikap.alias`:

```clojure
(defalias chip
  "A one-line status chip."
  [{:keys [label]} _children]
  [:text {:padding-x 0 :padding-y 0} label])

[:container {} [chip {:label "ready"}]]        ; var evaluates to the keyword
[:container {} [:my.ns/chip {:label "ready"}]] ; same tree, literal keyword
```

- An alias fn is `(fn [attrs children] tree)`: `attrs` is the element's props
  map without `:key`/`:ref`; `children` is a flat vector of raw child nodes,
  `[]` when none. Returning a seq splices roots.
- `register!` / `unregister!` are the programmatic surface. Registration is
  last-wins; the deregister fn removes the alias only while it still maps to
  the fn that registered it.
- Resolution happens at call time (only the keyword is captured), so a
  mounted alias never pins an old fn, but a re-registration takes effect on
  the component's next body run (an uncached body every pass; a memoized body
  on its next dep change). A body run with the alias unregistered throws.
- A backend's declared tags always win over aliases. Unregistered qualified
  keywords throw listing the registry and suggesting the nearest alias.
- Underneath an alias is an ordinary `ComponentFn`: reactions, `with-let`,
  refs, keyed reuse and the unchanged-subtree skip apply. Its match kind is
  the alias keyword (or explicit `:key`). Keyed alias tag changes remount.
- `defalias` defs the var to the **keyword**, not the fn. In an extension,
  register through `kmet.extension/register-alias!` so unload removes it;
  register top-level fns, never closures over extension state.
- `registered` is a snapshot for tooling/tests; `reset-registry!` is test
  isolation only. Not provided: `.class`/`#id` suffixes, attr merging with the
  alias root, per-render scopes.

## Reactive render cache — `track!`

Record components wrap their render body:

```clojure
(defcomponent Text [text-atom padding-x padding-y bg-fn cache-atom]
  (render [this width]
    (track! this width ...)))
```

Every `@atom` read in the body is recorded; when any changes, the cache
invalidates automatically — setters become plain `reset!`/`swap!` with no
manual invalidate call. Each read installs its watch **at the read**, so a
write that lands while the body runs invalidates the pass instead of caching
a value the atom no longer holds. Equal tracked values return the cached
result untouched. The component must have a `:cache-atom` field.

- **Helper reads:** the `@` rewrite is lexical to the body. A plain `@atom`
  inside a helper function called by the body is not tracked; read through
  `kmet.reakt.core/tracked-deref` at the helper's read site, or pass the
  value in. `tracked-deref` is an ordinary deref outside tracking scopes
  and also contributes discovered deps inside reactions and `compute`.
- **`track-deps`** declares dependencies whose values do not otherwise
  appear in the body: `(track-deps @a @b)`. It is a macro, so it works from a
  helper fn called by the body; calling it outside a tracking scope throws.
- **Cache contract:** a hit trusts its invalidation edges. Every tracked read
  installed its watch at the read; there is no value re-check on a hit, and a
  watch removed behind `track!` is not compensated. A hit also requires the
  component still owns its weakly-held registry entry. Reactions read during
  the body are still verified via their cells (an input write can mark a
  reaction dirty without notifying subscribers).
- **Self-invalidation:** a body that writes a ref it read invalidates itself;
  that pass is not cached and the next render re-runs it. Guarded writes that
  converge cost one extra pass; a body writing a new value every pass spins
  the frame loop. Read mutable inputs through non-tracking helpers or
  separate atoms.
- A throwing body leaves no watches, no registry entry and no cache.
- Atoms captured by watches are tracked through the weak registry
  (`kmet.reakt.weak`), so a watch never roots the component; collected
  components' watches are swept.
- Hosts install scheduling through `kmet.hikap.component/register-frame-hook!`
  / `unregister-frame-hook!`; `schedule-frame!` calls every registered hook
  and isolates failures. Hosts can coexist.

## Derived state — `compute`

```clojure
(defn compute [deps f])
(def agent-status-sub (kmet.hikap.core/compute [agent-state] :status))
```

Sugar over a reaction whose body reads each listed dep tracked and applies
`f` to their current values; anything `f` reads through tracked channels joins
the discovered set automatically, including helper functions that call
`tracked-deref`. Equal-value recomputation notifies nobody, so subscribing is
enough to stay live.

- Per-instance computes belong under `with-let` (created once, disposed with
  the instance through the initializer's auto-registered cleanup). Creating a
  compute directly in a render body throws: it would leak a reaction and
  cleanup on every pass.
- Shared computes are defined at top level (`(def ...)` is the registry).
- Pure alias of one atom (`(compute [a] identity)`) should be the atom
  itself: a reaction buys nothing there and costs more on reads.

## Lifecycle — dispose

Every component has `dispose` (idempotent); callers invoke it when a
component leaves (reconcile removal, overlay close, shutdown).

- **Two layers:** deterministic `dispose` for resources GC cannot release
  (timers, subscriptions, `with-let` finalizers); on top, the `track!`
  registry and reaction subscriptions are weak (`kmet.reakt.weak`) and swept
  when unreachable. The weak backstop runs no user cleanups.
- **Order is contractual:** children dispose first (their cleanups still see
  intact parent state), then the parent's store cleanups LIFO; a full
  `ComponentFn` dispose clears refs and retained child/tree/props/body state.
- Owned containers detach children through their lens before backend dispose
  so foreign children are not swept up by toolkit destruction.
- Owned containers are disposed recursively; hand-rolled implementors must
  include a `dispose` method (there is no universal default under SCI).
- Trees compiled outside a mount are disposed by their holder with
  `dispose-tree!`.

## Local state — `with-let`

```clojure
(defn timer [_props]
  (with-let [start (system-time)]          ;; init: once per instance
    (str "elapsed: " (- (system-time) start) "s")
    (finally (stop-timer!))))              ;; cleanup: once at dispose
```

Bindings initialize exactly once per component instance; the body re-runs
every pass with the same values. A top-level `(finally …)` is stolen as
cleanup (runs LIFO across nested with-lets). Cleanup is registered before
bindings run and reads stored values at dispose time: if a later init throws,
cleanup still runs for bindings initialized before it (uninitialized bindings
are nil); nothing initialized means no cleanup.

- Fn bodies must be pure per pass — creation-time side effects go in
  `with-let` init, cleanup in `finally`.
- Create subscriptions/computes once (under `with-let` or shared `def`s),
  never bare in the body.
- Works only inside a component body (the wrapper binds the store); calling
  from an async callback throws.
- A top-level `(try … (finally …))` in the body is captured by the cleanup
  extractor (same footgun as Reagent's) — nest the try inside a `let`.
- Using one expansion site twice in one render pass throws.

## Backend contract

A backend is a map:

```clojure
{:name            keyword identifying the backend
 :tags            closed host tag table: tag -> spec map
 :text-leaf       (fn [text props] component)
 :component?      (fn [x] bool) ; foreign spliced component? Records it refuses are rejected loudly at parse
 :entry-component (fn [entry] component) ; stack-entry payload, or nil
 :dispose!        (fn [component]) ; release one constructed component
 :render-items    (fn [items ctx]) ; render a ComponentFn's child items ({:c component …})
 :render          (fn [component ctx] output)
 :render-all      (fn [components ctx] output)
 :bind-context    (fn [component ctx thunk]) ; bind task render context around a body run
 :did-you-mean    (fn [name candidates] string) ; optional unknown-tag suggestion
 :apply           optional spec fn: (fn [component prev-props props] truthy-kept?)}
```

Tag specs: `:ctor` (props -> component), optional `:primary` child prop,
optional `:lens {:get :put}` for child containers, optional `:entries?` for
stack-entry maps, optional `:apply` for live prop patching. A backend's
`:component?` predicate is authoritative for foreign record nodes; backends
that own all toolkit widgets (Tk) return false and reject foreign splices.

## Tests

    bb test
    jolt test

For the JVM, start `clojure -M:test` (the `:test` alias adds `test/` and
points `kmet/reakt` at the sibling `../reakt` checkout), then require the
test namespaces and run `clojure.test/run-tests` in the REPL. There is no
separate JVM task runner equivalent to the `bb`/`jolt` tasks.

## License

Copyright © 2026 — present Marko Kocic <marko@euptera.com>

Licensed under the Eclipse Public License 2.0 ([EPL-2.0](LICENSE)).
