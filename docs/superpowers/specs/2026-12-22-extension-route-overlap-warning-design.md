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

- `CommonMode.defaultRoutes`: register default + mode routes through the recording proxy, then
  `addExtensionsConfiguration`, so extensions are added last (last added wins on identical keys).
  Plugins (`bind`, static routes) and filters keep their place.
- Extension resource classes are the ones `ExtensionLoader.load` hands to `routes::add`; collect them
  there as well.
- Overlap: same HTTP method, same segment count, and each segment pair is equal or at least one is a
  `:param`. Prefix applied before comparing. Exact duplicates (including `:id` vs `:taskId`) and
  shadowing get the same WARN; the message may say which one it is.
- Core routes are all class-based today (no lambda `get(pattern, ...)` routes in modes); lambda routes
  are not detected, which is acceptable.

## Left to the builder

- Proxy vs small hand-written recorder, and where the comparison helper lives.
- Exact wording of the WARN.
- Test: extend `CommonModeWebExtensionTest` (or a sibling) with an extension declaring `@Get("/version")`
  (override, extension now wins) and one shadowing a mode route; assert the response and the WARN.
