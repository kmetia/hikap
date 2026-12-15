# hikap

Toolkit-agnostic hiccup component engine and component runtime, built on the
standalone reakt reactive engine.

## Contract notes

- **Keys** win within the element kind. A keyed host tag or alias change
  remounts; a keyed fn component keeps its wrapper (and with-let state) and
  swaps its body fn (a fresh inline closure each pass invalidates the cached
  reaction; hoist fn components when memoization matters). Unkeyed matching
  uses tag / fn value / alias / record / string identity.
- **Ownership**: trees dispose only DSL-constructed components. Before a
  container is disposed its children are detached through the tag lens, so
  foreign spliced components stay alive and owned descendants are disposed by
  the engine. A full dispose clears refs and retained child/tree state.
  A backend whose `:component?` predicate refuses a record rejects it loudly
  at parse (Tk refuses foreign widget records; TUI accepts spliced
  IComponent records).
- **Frame hooks**: hosts register under an owner token with
  `kmet.hikap.component/register-frame-hook!` and unregister on stop; multiple
  hosts can coexist. `schedule-frame!` calls every registered hook.
- **Dependency tracking**: `track!` rewrites derefs in its body;
  `track-deps` is a macro that rewrites its own argument forms, works from
  helper fns, and throws outside a `track!` tracking scope.
- **with-let cleanup**: registered before bindings run and reads stored
  values at dispose time. If a later init throws, cleanup runs for bindings
  initialized before it (uninitialized bindings are nil); if none
  initialized, cleanup is skipped.

## Tests

    bb test
    jolt test

The JVM suite uses `clojure -M:test`; the `:test` alias points at the sibling
`../reakt` checkout.

## License

Copyright © 2026 — present Marko Kocic <marko@euptera.com>

Licensed under the Eclipse Public License 2.0 ([EPL-2.0](LICENSE)).
