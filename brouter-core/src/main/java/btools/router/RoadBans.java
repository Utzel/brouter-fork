package btools.router;

import java.util.Arrays;

import btools.util.CheapRuler;

/**
 * Roads a request must not ride along (fork) — parameter {@code avoidRoads}, one polyline per road:
 *   {@code <lon>,<lat>,<lon>,<lat>,...|...}
 *
 * A nogo line closes every way that touches it, so it also closes the crossings. This only closes
 * sections that run on the line: banned roads can still be crossed. The lines come from routes this
 * engine traced, so they lie exactly on the map's own geometry and the tolerance can be tiny. A road
 * next to it (a cycle path, the other carriageway) stays open.
 *
 * The segments sit in a hash grid, so a section costs a few array reads however long the list is.
 */
public final class RoadBans {
  private static final int CELL_LON = 400; // micro-degrees, ~25-30 m each way in Europe
  private static final int CELL_LAT = 250;
  private static final double TOLERANCE_M = 0.5;
  private static final double MIN_OVERLAP_M = 5.;

  // one entry per banned segment: lon1, lat1, lon2, lat2
  private int[] segments = new int[256];
  private int segmentCount = 0;
  // hash grid: head[bucket] -> entry; entries link to the next one and name their segment
  private int[] next = new int[256];
  private int[] entrySegment = new int[256];
  private int entryCount = 0;
  private final int[] head = new int[1 << 14];
  private int minLon = Integer.MAX_VALUE, maxLon = Integer.MIN_VALUE, minLat = Integer.MAX_VALUE, maxLat = Integer.MIN_VALUE;

  private RoadBans() {
    Arrays.fill(head, -1);
  }

  /** @return the index, or null when the parameter holds no line */
  public static RoadBans parse(String param) {
    RoadBans bans = new RoadBans();
    for (String line : param.split("\\|")) {
      String[] c = line.split(",");
      for (int i = 0; i + 3 < c.length; i += 2) {
        bans.add(lon(c[i]), lat(c[i + 1]), lon(c[i + 2]), lat(c[i + 3]));
      }
    }
    return bans.segmentCount == 0 ? null : bans;
  }

  private static int lon(String s) {
    return (int) ((Double.parseDouble(s) + 180.) * 1000000. + 0.5);
  }

  private static int lat(String s) {
    return (int) ((Double.parseDouble(s) + 90.) * 1000000. + 0.5);
  }

  private void add(int lon1, int lat1, int lon2, int lat2) {
    if (lon1 == lon2 && lat1 == lat2) return;
    int s = 4 * segmentCount;
    if (s == segments.length) segments = Arrays.copyOf(segments, 2 * s);
    segments[s] = lon1;
    segments[s + 1] = lat1;
    segments[s + 2] = lon2;
    segments[s + 3] = lat2;
    minLon = Math.min(minLon, Math.min(lon1, lon2));
    maxLon = Math.max(maxLon, Math.max(lon1, lon2));
    minLat = Math.min(minLat, Math.min(lat1, lat2));
    maxLat = Math.max(maxLat, Math.max(lat1, lat2));
    int steps = steps(lon1, lat1, lon2, lat2);
    int last = -1;
    for (int i = 0; i <= steps; i++) {
      int bucket = bucket(at(lon1, lon2, i, steps), at(lat1, lat2, i, steps));
      if (bucket == last) continue;
      last = bucket;
      if (entryCount == next.length) {
        next = Arrays.copyOf(next, 2 * entryCount);
        entrySegment = Arrays.copyOf(entrySegment, 2 * entryCount);
      }
      entrySegment[entryCount] = segmentCount;
      next[entryCount] = head[bucket];
      head[bucket] = entryCount++;
    }
    segmentCount++;
  }

  /** An even number of steps of at most a quarter cell, so the middle is always one of the points. */
  private static int steps(int lon1, int lat1, int lon2, int lat2) {
    double cells = Math.max(Math.abs((double) lon2 - lon1) / CELL_LON, Math.abs((double) lat2 - lat1) / CELL_LAT);
    return 2 * (int) Math.ceil(Math.max(1., 2. * cells));
  }

  private static int at(int from, int to, int i, int steps) {
    // the middle is rounded the same way in both directions
    return 2 * i == steps ? (int) (((long) from + to) >> 1) : from + (int) ((long) (to - from) * i / steps);
  }

  private int bucket(int lon, int lat) {
    int h = (lon / CELL_LON) * 73856093 ^ (lat / CELL_LAT) * 19349663;
    return (h ^ (h >>> 15)) & (head.length - 1);
  }

  /** true if this section runs along a banned road */
  public boolean covers(int lon1, int lat1, int lon2, int lat2) {
    if (Math.max(lon1, lon2) < minLon || Math.min(lon1, lon2) > maxLon
      || Math.max(lat1, lat2) < minLat || Math.min(lat1, lat2) > maxLat) return false;
    int steps = steps(lon1, lat1, lon2, lat2);
    int last = -1;
    for (int i = 0; i <= steps; i++) {
      int bucket = bucket(at(lon1, lon2, i, steps), at(lat1, lat2, i, steps));
      if (bucket == last) continue;
      last = bucket;
      for (int e = head[bucket]; e >= 0; e = next[e]) {
        int s = 4 * entrySegment[e];
        if (overlaps(lon1, lat1, lon2, lat2, segments[s], segments[s + 1], segments[s + 2], segments[s + 3])) return true;
      }
    }
    return false;
  }

  /** true if two segments lie on one line and share more than a point */
  private static boolean overlaps(int alon1, int alat1, int alon2, int alat2, int blon1, int blat1, int blon2, int blat2) {
    double[] scale = CheapRuler.getLonLatToMeterScales((alat1 + alat2) >> 1);
    double ax = (alon2 - alon1) * scale[0], ay = (alat2 - alat1) * scale[1];
    double bx = (blon2 - blon1) * scale[0], by = (blat2 - blat1) * scale[1];
    double ox = (blon1 - alon1) * scale[0], oy = (blat1 - alat1) * scale[1]; // from a's start to b's start
    double la = Math.sqrt(ax * ax + ay * ay), lb = Math.sqrt(bx * bx + by * by);
    if (la == 0. || lb == 0.) return false;
    // both ends of the shorter one have to lie on the line of the longer one
    double from, to, length;
    if (la >= lb) {
      if (Math.abs(ox * ay - oy * ax) / la > TOLERANCE_M) return false;
      if (Math.abs((ox + bx) * ay - (oy + by) * ax) / la > TOLERANCE_M) return false;
      from = (ox * ax + oy * ay) / la;
      to = ((ox + bx) * ax + (oy + by) * ay) / la;
      length = la;
    } else {
      if (Math.abs(ox * by - oy * bx) / lb > TOLERANCE_M) return false;
      if (Math.abs((ax - ox) * by - (ay - oy) * bx) / lb > TOLERANCE_M) return false;
      from = -(ox * bx + oy * by) / lb;
      to = ((ax - ox) * bx + (ay - oy) * by) / lb;
      length = lb;
    }
    double shared = Math.min(length, Math.max(from, to)) - Math.max(0., Math.min(from, to));
    return shared > Math.min(MIN_OVERLAP_M, 0.5 * Math.min(la, lb));
  }
}
