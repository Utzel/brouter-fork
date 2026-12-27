package btools.router;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;

import btools.util.CheapRuler;

/**
 * B2.1a curated-magnet spatial index (fork) — DENSE-ARRAY grid. Curated geometry is rasterized once
 * into a flat {@code byte[]} keyed by cell offset (cell size ~= radius); per-link {@link #weight} is
 * then a single array access (a 3x3 probe on a miss) — no hashmap, NO per-call allocation. The
 * previous hashmap cell-grid was O(1) too, but boxing a {@code long} key per section (millions of
 * calls/query) cost ~+440ms editor p95; a primitive array removes that. See docs/BROUTER-FORK.md (maps repo).
 *
 * Feature lives here + a ~6-line insert in OsmPath's section loop (same static API throughout B1/B2).
 *
 * Rasterization walks each SEGMENT (half-cell DDA), not just its vertices — vertex-only marking left
 * unmarked cells mid-segment wherever vertex spacing exceeded the cell size (corridor holes). Cells are
 * anisotropic (a longitude micro-degree is cos(lat)x shorter on the ground than a latitude one) so the
 * lon cell spans more micro-degrees than the lat cell to keep the corridor ~square in metres.
 *
 * Hot-reload (FS3): the rasterized geometry lives in an immutable {@link Grid} held behind a volatile
 * reference. {@link #reloadIfChanged()} (called once per route request) re-reads the file when its
 * mtime changes and swaps the grid atomically — so curated / favorite / trust edits take effect
 * without a server restart, and a concurrent hot-path read always sees a fully-consistent grid.
 *
 * Input (system property {@code magnet.file}) — one polyline per line (no JSON dep):
 *   {@code <trust>|<lon>,<lat>;<lon>,<lat>;...}
 * Config (system properties):
 *   -Dmagnet.strength=&lt;0..1&gt;    pull strength (0 = off =&gt; byte-identical to stock)
 *   -Dmagnet.radius=&lt;meters&gt;     corridor half-width; drives the cell size (default 80)
 *   -Dmagnet.floor=&lt;f&gt;           costfactor floor to keep A* admissible (default 0.3)
 *   -Dmagnet.dirTolerance=&lt;deg&gt;  bearing tolerance; &gt;=180 = direction-agnostic (default 181)
 */
public final class MagnetIndex {
  private static final int PAD = 2; // guard cells so a 3x3 probe never leaves the array
  private static final short UNSET = Short.MIN_VALUE; // bearing sentinel: no bearing yet (0 == due north, a valid bearing)
  private static final short ANY = Short.MAX_VALUE;   // bearing sentinel: cell carries diverging routes => direction-agnostic
  private static final double strength, floor, dirTolerance, radiusM;

  /**
   * The rasterized grid — immutable once built, so the whole thing can be swapped atomically on
   * reload. A stale hot-path read sees a fully-consistent old grid, never a half-updated one (which
   * with the previous scattered statics could have indexed a new array with an old base => OOB).
   */
  private static final class Grid {
    final int cellx, celly, baseCx, baseCy, w, h;
    final byte[] trust;    // trust*100 per cell (0 = no curated)
    final short[] bearing; // representative bearing (deg, -180..180) per curated cell, or ANY/UNSET
    final int[] neighbors; // 8-neighbour cell offsets (precomputed: no per-call allocation on the miss path)

    Grid(int cellx, int celly, int baseCx, int baseCy, int w, int h, byte[] trust, short[] bearing) {
      this.cellx = cellx;
      this.celly = celly;
      this.baseCx = baseCx;
      this.baseCy = baseCy;
      this.w = w;
      this.h = h;
      this.trust = trust;
      this.bearing = bearing;
      this.neighbors = new int[]{ -h - 1, -h, -h + 1, -1, 1, h - 1, h, h + 1 };
    }
  }

  private static volatile Grid grid;
  private static volatile long loadedMtime = -1L;

  static {
    strength = Double.parseDouble(System.getProperty("magnet.strength", "0"));
    floor = Double.parseDouble(System.getProperty("magnet.floor", "0.3"));
    dirTolerance = Double.parseDouble(System.getProperty("magnet.dirTolerance", "181"));
    radiusM = Double.parseDouble(System.getProperty("magnet.radius", "80"));
    reloadIfChanged(); // initial load (grid stays null if no file / empty / unreadable)
  }

  /**
   * Re-read the magnet file if its mtime changed, and swap the grid. Called once per route request.
   * Fast path (unchanged file) is a stat + volatile compare — negligible next to a multi-ms route.
   */
  public static void reloadIfChanged() {
    String file = System.getProperty("magnet.file");
    if (file == null) return;
    long m = new File(file).lastModified();
    if (m != 0L && m != loadedMtime) {
      synchronized (MagnetIndex.class) {
        if (m != loadedMtime) {
          try {
            grid = build(file);
          } catch (Exception e) {
            System.err.println("MagnetIndex: reload failed, keeping previous grid (" + e + ")");
          }
          loadedMtime = m; // don't re-attempt the same (possibly broken) file every request
        }
      }
    }
  }

  /** Parse + rasterize the magnet file into an immutable {@link Grid}, or null if empty. */
  private static Grid build(String file) throws Exception {
    final int celly = Math.max(1, (int) (radiusM * 1000000. / 111320.)); // lat cell: ~rad metres in latitude micro-degrees
    // pass 1: parse points, find bbox
    int minLon = Integer.MAX_VALUE, maxLon = Integer.MIN_VALUE, minLat = Integer.MAX_VALUE, maxLat = Integer.MIN_VALUE;
    java.util.List<int[]> polyLon = new java.util.ArrayList<>();
    java.util.List<int[]> polyLat = new java.util.ArrayList<>();
    java.util.List<Float> polyTrust = new java.util.ArrayList<>();
    try (BufferedReader r = new BufferedReader(new FileReader(file))) {
      String line;
      while ((line = r.readLine()) != null) {
        line = line.trim();
        if (line.isEmpty() || line.startsWith("#")) continue;
        int bar = line.indexOf('|');
        float t = 1.f;
        String pts = line;
        if (bar >= 0) {
          try { t = Float.parseFloat(line.substring(0, bar).trim()); } catch (Exception e) { t = 1.f; }
          pts = line.substring(bar + 1);
        }
        String[] pp = pts.split(";");
        int[] plon = new int[pp.length];
        int[] plat = new int[pp.length];
        int n = 0;
        for (String p : pp) {
          int c = p.indexOf(',');
          if (c < 0) continue;
          int ilon = (int) ((Double.parseDouble(p.substring(0, c).trim()) + 180.) * 1000000. + 0.5);
          int ilat = (int) ((Double.parseDouble(p.substring(c + 1).trim()) + 90.) * 1000000. + 0.5);
          plon[n] = ilon; plat[n] = ilat; n++;
          if (ilon < minLon) minLon = ilon; if (ilon > maxLon) maxLon = ilon;
          if (ilat < minLat) minLat = ilat; if (ilat > maxLat) maxLat = ilat;
        }
        if (n >= 2) { polyLon.add(java.util.Arrays.copyOf(plon, n)); polyLat.add(java.util.Arrays.copyOf(plat, n)); polyTrust.add(t); }
      }
    }
    if (polyLon.isEmpty()) return null;

    // anisotropic cells: a lon micro-degree is cos(midLat)x shorter on the ground, so the lon cell
    // spans MORE micro-degrees to cover ~rad metres (else the E-W corridor is ~cos(lat) too tight).
    double midLatDeg = (((double) minLat + (double) maxLat) / 2.) / 1000000. - 90.;
    double cosLat = Math.cos(Math.toRadians(midLatDeg));
    if (cosLat < 0.1) cosLat = 0.1; // guard near the poles
    final int cellx = Math.max(1, (int) (celly / cosLat));

    final int bcx = Math.floorDiv(minLon, cellx) - PAD;
    final int bcy = Math.floorDiv(minLat, celly) - PAD;
    final int w = Math.floorDiv(maxLon, cellx) - Math.floorDiv(minLon, cellx) + 1 + 2 * PAD;
    final int h = Math.floorDiv(maxLat, celly) - Math.floorDiv(minLat, celly) + 1 + 2 * PAD;
    final byte[] tr = new byte[w * h];
    final short[] br = new short[w * h];
    java.util.Arrays.fill(br, UNSET);
    // pass 2: rasterize each SEGMENT via a half-cell DDA so no crossed cell is skipped.
    for (int k = 0; k < polyLon.size(); k++) {
      int[] plon = polyLon.get(k), plat = polyLat.get(k);
      byte tb = (byte) Math.round(Math.max(0.f, Math.min(1.f, polyTrust.get(k))) * 100.f);
      for (int i = 0; i + 1 < plon.length; i++) {
        int lon0 = plon[i], lat0 = plat[i], dlon = plon[i + 1] - lon0, dlat = plat[i + 1] - lat0;
        if (dlon == 0 && dlat == 0) continue; // duplicate point: no segment, no bearing
        double[] sc = CheapRuler.getLonLatToMeterScales((lat0 + plat[i + 1]) >> 1);
        short seg = (short) Math.round(Math.toDegrees(Math.atan2(dlon * sc[0], dlat * sc[1]))); // constant along the segment
        int steps = (int) Math.ceil(2. * Math.max(Math.abs((double) dlon) / cellx, Math.abs((double) dlat) / celly));
        if (steps < 1) steps = 1;
        for (int s = 0; s <= steps; s++) {
          int lon = lon0 + (int) ((long) dlon * s / steps);
          int lat = lat0 + (int) ((long) dlat * s / steps);
          int idx = (Math.floorDiv(lon, cellx) - bcx) * h + (Math.floorDiv(lat, celly) - bcy);
          if (tb > tr[idx]) tr[idx] = tb;
          if (br[idx] == UNSET) br[idx] = seg;                                  // first writer sets the bearing
          else if (br[idx] != ANY && angleDiff(seg, br[idx]) > 45.) br[idx] = ANY; // diverging route => agnostic
        }
      }
    }
    int cells = 0;
    int mr = 0;
    for (byte b : tr) {
      if (b != 0) cells++;
      if (b < 100 && b > mr) mr = b;
    }
    maxRegular = mr / 100.;
    System.out.println("MagnetIndex ACTIVE (dense-array): " + cells + " curated cells in " + w + "x" + h
      + " grid, cellx=" + cellx + " celly=" + celly + " units, strength=" + strength + " radius=" + radiusM + " floor=" + floor + " dirTol=" + dirTolerance);
    return new Grid(cellx, celly, bcx, bcy, w, h, tr, br);
  }

  public static boolean active() {
    return grid != null;
  }

  public static double strength() {
    return strength;
  }

  public static double floor() {
    return floor;
  }

  /** fraction [0..1] by which this section sits in the curated corridor (trust- and direction-weighted). */
  public static double weight(int lon1, int lat1, int lon2, int lat2) {
    final Grid g = grid; // one volatile read; the rest is a consistent snapshot
    if (g == null) return 0.;
    int mlon = (lon1 + lon2) >> 1;
    int mlat = (lat1 + lat2) >> 1;
    int ix = Math.floorDiv(mlon, g.cellx) - g.baseCx;
    int iy = Math.floorDiv(mlat, g.celly) - g.baseCy;
    if (ix < 1 || ix >= g.w - 1 || iy < 1 || iy >= g.h - 1) return 0.; // outside curated bbox (+guard) => far
    int idx = ix * g.h + iy;
    byte t = g.trust[idx];
    if (t == 0) { // soft edge: probe 8 neighbours, take the STRONGEST (no direction bias, no allocation)
      int found = 0, fi = -1;
      for (int o : g.neighbors) { int j = idx + o; int nt = g.trust[j]; if (nt > found) { found = nt; fi = j; } }
      if (found == 0) return 0.;
      if (dirTolerance < 180. && !dirAgnostic(g.bearing[fi]) && !dirOk(lon1, lat1, lon2, lat2, mlat, g.bearing[fi])) return 0.;
      return 0.5 * (found / 100.);
    }
    if (dirTolerance < 180. && !dirAgnostic(g.bearing[idx]) && !dirOk(lon1, lat1, lon2, lat2, mlat, g.bearing[idx])) return 0.;
    return t / 100.;
  }

  /**
   * True if this section's cell is squarely within a ★ Favorites-trust (trust==1.0) cell — no
   * soft-edge neighbour probing, unlike {@link #weight}: a section either sits in a favorite cell
   * or it doesn't. Gates {@code favoriteStrength} independently of {@code magnetStrength} in
   * OsmPath's magnet cost block (FS5). Note: the grid keeps only the highest trust per cell
   * ({@code build()}'s {@code if (tb > tr[idx])}), so a favorite and a regular curated line sharing
   * a cell reads as favorite-only here — the same precision limit {@link #weight} already has.
   */
  public static boolean isFavorite(int lon1, int lat1, int lon2, int lat2) {
    final Grid g = grid;
    if (g == null) return false;
    int mlon = (lon1 + lon2) >> 1;
    int mlat = (lat1 + lat2) >> 1;
    int ix = Math.floorDiv(mlon, g.cellx) - g.baseCx;
    int iy = Math.floorDiv(mlat, g.celly) - g.baseCy;
    if (ix < 1 || ix >= g.w - 1 || iy < 1 || iy >= g.h - 1) return false;
    return g.trust[ix * g.h + iy] >= 100;
  }

  private static boolean dirAgnostic(short b) {
    return b == ANY || b == UNSET; // ANY = diverging routes; UNSET is defensive (a curated cell always has a bearing)
  }

  private static double angleDiff(double a, double b) {
    double d = Math.abs(a - b) % 360.;
    return d > 180. ? 360. - d : d;
  }

  private static boolean dirOk(int lon1, int lat1, int lon2, int lat2, int mlat, short cellBrg) {
    double[] sc = CheapRuler.getLonLatToMeterScales(mlat);
    double sectBrg = Math.toDegrees(Math.atan2((lon2 - lon1) * sc[0], (lat2 - lat1) * sc[1]));
    return angleDiff(sectBrg, cellBrg) <= dirTolerance;
  }

  // No initialiser: it would run after the static block and reset the loaded value.
  private static volatile double maxRegular;

  /** Highest trust among cells that are not favorites. */
  public static double maxRegularTrust() {
    return maxRegular;
  }
}
