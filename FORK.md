# BRouter — magnet fork

A fork of [BRouter](https://github.com/abrensch/brouter) that adds **per-request curated-geometry
magnetism** plus a couple of routing-preference hooks, on top of upstream **v1.7.9**. Everything is
off by default: with no magnet file configured and default request params, routes are byte-identical
to stock BRouter.

See upstream's [`README.md`](README.md) for BRouter itself (build, profiles, segment tiles, the
RouteServer HTTP API). This file covers only what the fork adds.

## What the fork adds

- **Curated magnet** (`MagnetIndex`, `OsmPath`) — curated polylines are rasterized once into a
  dense-array spatial grid (loaded from the `magnet.file` system property); each routed section that
  falls in the corridor has its cost pulled toward a floor that is *relative to the section's own
  cost*. So the magnet reroutes onto trusted geometry without ever dragging the route onto a surface
  the profile penalises — a way the profile charges heavily stays avoided even at full strength.
- **Favorites tier** (`favoriteStrength`) — an independent magnet strength applied only on cells
  whose baked-in trust marks them as favorites; the two tiers never affect each other's cells, so
  "curated pull off, favorites pull max" routes through favorites alone, and vice versa.
- **Steepness bias** (`steepnessBias`, −1..1) — a multiplicative, cost-only preference for climbs
  (>0) or flat (<0). It reorders equally-affordable ways (hillier vs flatter of the same surface)
  without overriding the profile's surface preference, and only ever *raises* cost, so the search
  cutoff stays admissible.
- **Hot-reload** — the magnet geometry re-reads when its file's mtime changes (checked once per
  request), so curated / favorite / trust edits take effect with no server restart.

The magnet path also gates the pass-2 A\* factor to 0 (plain Dijkstra) while a magnet is active,
because the sub-1.0 relative cost floor would otherwise make the `cost + airdistance` cutoff
inadmissible and over-prune into higher-cost routes.

## Config

Server system properties:

```
-Dmagnet.file=<path>        one polyline per line:  <trust>|<lon>,<lat>;<lon>,<lat>;...
-Dmagnet.strength=<0..1>    default pull strength (0 = off => byte-identical to stock)
-Dmagnet.radius=<meters>    corridor half-width; drives the grid cell size (default 80)
-Dmagnet.floor=<f>          relative cost floor that keeps A* admissible (default 0.3)
```

Per-request parameters (RouteServer): `magnetStrength`, `magnetFloor`, `favoriteStrength`,
`steepnessBias` — all clamped server-side.

## Build

Same as upstream — a fat jar for the RouteServer:

```
./gradlew :brouter-server:fatJar
```

## License

Unchanged from upstream — see [`LICENSE`](LICENSE).
