# Warn when extension routes override or overlap core routes (#2629)

## Intent

Extension jars can silently replace (same method + pattern) or shadow (different pattern matching the
same URL) Datashare routes. Overriding is sometimes deliberate, so it stays allowed. The goal is that it
is never silent, and that the outcome does not depend on which core resource was hit.

## Goals

- Log one WARN per extension route that overrides or overlaps a core route, at startup, naming the
  HTTP method, the extension class + its pattern, and the core class + its pattern.
- Same rule everywhere: on an exact duplicate, the extension wins. Today it beats `RootResource`,
  `SettingsResource`, `OpenApiResource`, `StatusResource` but loses to mode routes.

## Non-goals

- Refusing or skipping extension routes, failing startup.
- Changing fluent-http's shadowing order (fewer params first); we only warn about it.
- Extension vs extension collisions.

## Approaches

1. **Record core resource classes, then compare (picked).** Wrap `Routes` (an interface) in a
   `java.lang.reflect.Proxy` that records `add(Class)` / `add(String prefix, Class)` calls while default
   and mode routes register; load extensions afterwards; compare using fluent-http's public
   `AnnotationHelper.parseAnnotations`. Covers override and shadowing, stays in Datashare.
2. Hook fluent-http's `RouteSorter` to log key collisions: exact duplicates only, needs a fork release.
3. Hardcoded list of core resources: drifts as resources are added.

## Design

- `CommonMode.defaultRoutes`: register default routes, mode routes and the plugins folder through the
  recording proxy, then the extensions, so they are added last (last added wins on identical keys) and get
  the `@Policy` / `@TaskPolicy` checks registered by the mode.
- Each extension class is compared right after it is added, so a rejected extension is not reported.
- Overlap: some URL matches both patterns according to fluent-http's own `UriParser`, for the same HTTP
  method. A GET route also answers HEAD requests, so GET and HEAD routes are compared too.
- The WARN says who answers: only an identical pattern is replaced. Otherwise `UriParser.compareTo` decides
  between "shadows" and "is shadowed by". Patterns it ranks equal, like `:id` and `:taskId`, have an
  undefined order, so an extension must reuse the exact core pattern to override it.
- The WARN also says when the core route has an access policy that the extension route lacks.
- An extension GET or HEAD route matching files of the plugins folder gets its own WARN.
- Core routes are all class-based today; lambda routes are not detected, which is acceptable.
