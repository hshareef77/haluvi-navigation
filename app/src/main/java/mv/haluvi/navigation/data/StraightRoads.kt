package mv.haluvi.navigation.data

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Puts a straight road (coast [a] to coast [b]) on the downloaded roads:
 *  1. map road pieces lying along the line get its name (a map road that leaves the line is split there);
 *  2. parts of the line without a map road are added, joined to the pieces at their ends;
 *  3. the added parts are joined to every road they cross, and to road ends close to them.
 * Works in metres on a flat projection around [a] (an island is small enough for that).
 */
object StraightRoads {
    private const val ON_LINE_M = 10.0
    private const val MAX_ANGLE_SIN = 0.42 // about 25 degrees
    private const val JOIN_END_M = 12.0

    private class Frame(a: DoubleArray, b: DoubleArray) {
        val lat0 = a[0]; val lon0 = a[1]
        val k = cos(Math.toRadians(lat0))
        val bx = (b[1] - lon0) * 111320 * k; val by = (b[0] - lat0) * 110540
        val len = hypot(bx, by)
        val ux = bx / len; val uy = by / len
        fun xy(p: DoubleArray) = doubleArrayOf((p[1] - lon0) * 111320 * k, (p[0] - lat0) * 110540)
        fun along(p: DoubleArray): Double { val q = xy(p); return q[0] * ux + q[1] * uy }
        fun off(p: DoubleArray): Double { val q = xy(p); return abs(-q[0] * uy + q[1] * ux) }
        fun at(t: Double) = doubleArrayOf(lat0 + (uy * t) / 110540, lon0 + (ux * t) / (111320 * k))
    }

    fun apply(roads: List<DownloadedRoad>, name: String, a: DoubleArray, b: DoubleArray): List<DownloadedRoad> {
        val f = Frame(a, b)
        if (f.len < 20) return roads
        fun onLine(p: DoubleArray, q: DoubleArray): Boolean {
            if (f.off(p) > ON_LINE_M || f.off(q) > ON_LINE_M) return false
            val t1 = f.along(p); val t2 = f.along(q)
            if (t1 < -5 || t1 > f.len + 5 || t2 < -5 || t2 > f.len + 5) return false
            val pa = f.xy(p); val pb = f.xy(q)
            val dx = pb[0] - pa[0]; val dy = pb[1] - pa[1]
            val l = hypot(dx, dy)
            if (l < 8) return true
            val sin = abs(dx * f.uy - dy * f.ux) / l
            return sin <= MAX_ANGLE_SIN
        }

        // 1. Split roads into pieces on and off the line; pieces on it get the name.
        val out = ArrayList<DownloadedRoad>()
        data class Covered(val tMin: Double, val nMin: DoubleArray, val tMax: Double, val nMax: DoubleArray)
        val covered = ArrayList<Covered>()
        for (r in roads) {
            val pts = r.points
            if (pts.size < 2) { out.add(r); continue }
            val flags = (0 until pts.size - 1).map { onLine(pts[it], pts[it + 1]) }
            if (flags.none { it }) { out.add(r); continue }
            var start = 0
            for (i in 1..flags.size) {
                if (i == flags.size || flags[i] != flags[start]) {
                    val piece = pts.subList(start, i + 1).toList()
                    if (flags[start]) {
                        out.add(r.copy(name = name, points = piece, userNamed = true))
                        val first = piece.minByOrNull { f.along(it) }!!; val last = piece.maxByOrNull { f.along(it) }!!
                        covered.add(Covered(f.along(first), first, f.along(last), last))
                    } else out.add(r.copy(points = piece))
                    start = i
                }
            }
        }

        // 2. Missing parts of the line: from coast to the first piece, between pieces, from the last piece to coast.
        covered.sortBy { it.tMin }
        val gaps = ArrayList<Pair<DoubleArray, DoubleArray>>()
        var curT = 0.0
        var curP = f.at(0.0)
        var atCoast = true
        for (c in covered) {
            if (c.tMax <= curT) continue
            val gap = c.tMin - curT
            if (if (atCoast) gap > 12 else gap > 0.5) gaps.add(curP to c.nMin)
            curT = c.tMax; curP = c.nMax; atCoast = false
        }
        if (f.len - curT > 12) gaps.add(curP to f.at(f.len))

        // 3. Each missing part joins the roads it crosses and road ends near it.
        for ((p, q) in gaps) {
            val line = arrayListOf(p, q)
            val inserts = ArrayList<Pair<Double, DoubleArray>>() // position along p-q, point
            val pp = f.xy(p); val qq = f.xy(q)
            val gdx = qq[0] - pp[0]; val gdy = qq[1] - pp[1]
            val glen2 = gdx * gdx + gdy * gdy
            if (glen2 < 1) continue
            for (ri in out.indices) {
                val r = out[ri]
                val pts = r.points.toMutableList()
                var changed = false
                var i = 0
                while (i < pts.size - 1) {
                    val c1 = f.xy(pts[i]); val c2 = f.xy(pts[i + 1])
                    val sdx = c2[0] - c1[0]; val sdy = c2[1] - c1[1]
                    val den = gdx * sdy - gdy * sdx
                    if (abs(den) > 1e-9) {
                        val t = ((c1[0] - pp[0]) * sdy - (c1[1] - pp[1]) * sdx) / den
                        val u = ((c1[0] - pp[0]) * gdy - (c1[1] - pp[1]) * gdx) / den
                        if (t > 0.01 && t < 0.99 && u > 0.01 && u < 0.99) {
                            val x = doubleArrayOf(p[0] + (q[0] - p[0]) * t, p[1] + (q[1] - p[1]) * t)
                            inserts.add(t to x)
                            pts.add(i + 1, x); changed = true; i++
                        }
                    }
                    i++
                }
                // A road end close to the new part (a road that stops just before it): join it.
                for (atEnd in listOf(false, true)) {
                    val e = if (atEnd) pts.last() else pts.first()
                    val ex = f.xy(e)
                    val t = (((ex[0] - pp[0]) * gdx + (ex[1] - pp[1]) * gdy) / glen2)
                    if (t <= 0.02 || t >= 0.98) continue
                    val cx = pp[0] + gdx * t; val cy = pp[1] + gdy * t
                    val d = sqrt((ex[0] - cx) * (ex[0] - cx) + (ex[1] - cy) * (ex[1] - cy))
                    if (d in 0.5..JOIN_END_M) {
                        val x = doubleArrayOf(p[0] + (q[0] - p[0]) * t, p[1] + (q[1] - p[1]) * t)
                        inserts.add(t to x)
                        if (atEnd) pts.add(x) else pts.add(0, x)
                        changed = true
                    }
                }
                if (changed) out[ri] = r.copy(points = pts)
            }
            inserts.sortBy { it.first }
            inserts.forEachIndexed { k, (_, x) -> line.add(1 + k, x) }
            out.add(DownloadedRoad(name, line, "residential", false, userNamed = true, recorded = true))
        }
        return out
    }
}
