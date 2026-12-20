# Native Module Dependency Direction

Issue #13 removed the `:core:database -> :core:network` layering inversion.

- `:core:model` is the stable shared domain leaf: track/collection types,
  reason lines, bounded LRU, recording identity, and shared storage/UI caps
  (`StorageLimits.kt`). It has no native-module dependencies.
- `:core:database` depends on `:core:model` only. It must never import
  `com.tsf.music.core.network` or depend on `:core:network`, `:core:audio`,
  `:core:search`, `:core:mindbeat`, or any `:feature:*` module. This is
  locked by `LayeringGuardTest`.
- `:core:network` depends on `:core:model` and owns provider/network tuning
  only (`PROVIDER_FETCH_TIMEOUT_MS`, `CIPHER_CACHE_TTL_MS`,
  `ImagePrewarmLimits`).
- `:core:search`, `:core:mindbeat`, `:core:audio`, and `:feature:*` may depend
  on `:core:model` and the lower-level core modules they need; they must not
  create cycles back through `:core:database`.
