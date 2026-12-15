package mv.haluvi.navigation.nav

import mv.haluvi.navigation.AppGraph
import mv.haluvi.navigation.core.Geo
import mv.haluvi.navigation.core.LatLon
import mv.haluvi.navigation.data.DownloadedRoad
import mv.haluvi.navigation.data.BusRouteTopology
import mv.haluvi.navigation.data.TravelMode
import mv.haluvi.navigation.net.Route
import mv.haluvi.navigation.net.RouteStep
import mv.haluvi.navigation.transport.BusRouteGeometry
import java.util.Locale
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Turn-by-turn routes calculated on the phone from downloaded OpenStreetMap roads (no internet).
 * Instructions work without road names: "In 40 meters, turn left", "take the second road on the right",
 * "turn right after the harbour" (landmarks from saved and downloaded places).
 */
object OfflineRouter {
    private const val WALK_MPS = 1.3
    private const val DRIVE_MPS = 7.0

    private class Edge(val to: Int, val length: Double, val road: Int)
    private val MAJOR = setOf("primary", "secondary", "tertiary")
    private val MINOR = setOf("footway", "path", "steps", "track", "service", "cycleway")

    private class Graph {
        val nodes = ArrayList<LatLon>()
        private val osmNodes = HashMap<Long, Int>()
        private val legacyNodes = HashMap<String, Int>()
        private val nodesAtCoordinate = HashMap<String, MutableSet<Int>>()
        val adj = ArrayList<MutableList<Edge>>()

        fun newNode(p: LatLon): Int {
            val index = nodes.size
            nodes.add(p)
            adj.add(ArrayList())
            return index
        }

        fun node(p: LatLon, layer: String, verifiedOsmNodeId: Long?): Int {
            val coord = coordinateKey(p.lat, p.lon, layer)
            if (verifiedOsmNodeId != null) {
                val verified = osmNodes.getOrPut(verifiedOsmNodeId) { newNode(p) }
                nodesAtCoordinate.getOrPut(coord) { HashSet() }.add(verified)
                return verified
            }
            val verified = nodesAtCoordinate[coord]?.singleOrNull()
            return verified ?: legacyNodes.getOrPut(coord) { newNode(p) }
        }

        fun addEdge(a: Int, b: Int, road: Int, oneway: Boolean) {
            val d = Geo.distance(nodes[a].lat, nodes[a].lon, nodes[b].lat, nodes[b].lon)
            adj[a].add(Edge(b, d, road))
            if (!oneway) adj[b].add(Edge(a, d, road))
        }
    }

    /** Roads of the islands at both ends (the same island, or islands joined by a causeway). */
    private fun roadsFor(from: LatLon, to: LatLon): List<DownloadedRoad> {
        val g = AppGraph
        val keys = LinkedHashSet<String>()
        for (p in listOf(from, to)) {
            (g.shapes.islandAt(p.lat, p.lon) ?: g.islands.nearest(p.lat, p.lon)?.takeIf { it.distance <= 3000 }?.island)?.let { isl ->
                keys.add(isl.key)
                // Joined islands share one outline: include all of them.
                g.shapes.ringId(isl.key)?.let { rid -> (g.islands.allIslands + g.shapes.extras).filter { g.shapes.ringId(it.key) == rid }.forEach { keys.add(it.key) } }
            }
        }
        val roads = keys.flatMap { g.store.loadRoads(it) }.toMutableList()
        // Islands joined by a bridge or causeway (Male' - Hulhule' - Hulhumale', Addu link road ...) are one road
        // network: add nearby islands whose roads share a point with the roads loaded so far.
        val candidates = (g.islands.allIslands + g.shapes.extras).filter { isl ->
            isl.key !in keys && listOf(from, to).any { Geo.distance(it.lat, it.lon, isl.lat, isl.lon) <= 15_000 }
        }.sortedBy { minOf(Geo.distance(from.lat, from.lon, it.lat, it.lon), Geo.distance(to.lat, to.lon, it.lat, it.lon)) }.take(25)
        val nodes = HashSet<String>()
        roads.forEach { nodes.addAll(topologyKeys(it)) }
        val loaded = HashMap<String, List<DownloadedRoad>>()
        var grew = true
        var rounds = 0
        while (grew && rounds < 6) {
            grew = false; rounds++
            for (isl in candidates) {
                if (isl.key in keys) continue
                val rs = loaded.getOrPut(isl.key) { g.store.loadRoads(isl.key) }
                if (rs.isEmpty()) continue
                if (rs.any { r -> topologyKeys(r).any { it in nodes } }) {
                    keys.add(isl.key); roads.addAll(rs); grew = true
                    rs.forEach { nodes.addAll(topologyKeys(it)) }
                }
            }
        }
        return roads
    }

    /** True when roads are downloaded for the island at this point. */
    fun available(p: LatLon): Boolean = roadsFor(p, p).isNotEmpty()

    /**
     * Calculates a route, or returns null when no roads are downloaded or the points cannot be connected.
     * [destinationName] is used in the final instruction.
     */
    fun route(from: LatLon, to: LatLon, mode: TravelMode): Route? = routes(from, to, mode, 1).firstOrNull()

    /** Use the existing verified road graph once for all legs of a single RTL service. */
    internal fun busGeometry(topology: BusRouteTopology): BusRouteGeometry {
        val stops = topology.stops.map { LatLon(it.stop.lat, it.stop.lon) }
        if (stops.size < 2) return BusRouteGeometry(topology, emptyList())
        val roads = roadsFor(stops.first(), stops.last()).filter { it.nodeIdsVerified && isMotorAccessAllowed(it) }
        if (roads.isEmpty()) return BusRouteGeometry(topology, emptyList())
        val (graph, roadNodes) = buildGraph(roads, TravelMode.DRIVING)
        val positions = stops.map { nearestSegment(roads, it)?.takeIf { point -> point.distance <= 40.0 } }
        val snaps = addSnaps(graph, roads, roadNodes, positions.filterNotNull(), TravelMode.DRIVING).iterator()
        val nodes = positions.map { if (it == null) null else snaps.next().first }
        val count = if (topology.continuous) stops.size else stops.lastIndex
        val paths = (0 until count).map { i ->
            val j = (i + 1) % stops.size
            val start = nodes[i]
            val end = nodes[j]
            if (start == null || end == null) null
            else astar(graph, start, end) { _, edge -> edge.length }?.takeIf { it.size >= 2 }
        }
        val bridgeNames = paths.map { path -> path?.zipWithNext { a, b ->
            val edge = graph.adj[a].firstOrNull { it.to == b }
            val road = edge?.let { roads[it.road] }
            road?.takeIf(::isBridgeOrCauseway)?.name?.takeIf(String::isNotBlank)
        }.orEmpty() }
        return BusRouteGeometry(topology, paths.map { path -> path?.map(graph.nodes::get) }, bridgeNames)
    }

    internal fun walkingDistances(from: LatLon, destinations: List<LatLon>, towardsOrigin: Boolean = false): List<Double?> {
        return pathDistances(roadsFor(from, from), from, destinations, TravelMode.WALKING, towardsOrigin)
    }

    internal fun pathDistances(source: List<DownloadedRoad>, from: LatLon, destinations: List<LatLon>, mode: TravelMode,
                               towardsOrigin: Boolean = false): List<Double?> {
        val roads = source.filter { if (mode == TravelMode.DRIVING) isMotorAccessAllowed(it) else pedestrianAllowed(it) }
        if (roads.isEmpty()) return List(destinations.size) { null }
        val (graph, roadNodes) = buildGraph(roads, mode)
        val positions = (listOf(from) + destinations).map { nearestSegment(roads, it)?.takeIf { point -> point.distance <= 65.0 } }
        if (positions.firstOrNull() == null) return List(destinations.size) { null }
        val snapped = addSnaps(graph, roads, roadNodes, positions.filterNotNull(), mode).iterator()
        val start = snapped.next()
        return positions.drop(1).map { position ->
            if (position == null) null else {
                val end = snapped.next()
                val (a, b) = if (towardsOrigin) end to start else start to end
                astar(graph, a.first, b.first) { _, edge -> edge.length }?.zipWithNext()?.sumOf { (u, v) ->
                    Geo.distance(graph.nodes[u].lat, graph.nodes[u].lon, graph.nodes[v].lat, graph.nodes[v].lon)
                }?.plus(start.second + end.second)
            }
        }
    }

    /**
     * Up to [max] clearly different routes, easiest first: fewest turns, named and main roads rather than small lanes,
     * fewest main roads to cross. Alternatives are found by making the roads of earlier routes more costly.
     */
    fun routes(from: LatLon, to: LatLon, mode: TravelMode, max: Int = 3): List<Route> {
        val roads = roadsFor(from, to).filter { road ->
            if (mode == TravelMode.DRIVING) isMotorAccessAllowed(road)
            else pedestrianAllowed(road)
        }
        if (roads.isEmpty()) return emptyList()
        val (g, roadNodes) = buildGraph(roads, mode)
        val positions = listOf(from, to).map { nearestSegment(roads, it) ?: return emptyList() }
        val (start, end) = addSnaps(g, roads, roadNodes, positions, mode)
        val maxSnap = if (mode == TravelMode.WALKING) 150.0 else 250.0
        if (start.second > maxSnap || end.second > maxSnap) return emptyList()

        fun ease(e: Edge): Double {
            val r = roads.getOrNull(e.road) ?: return 1.0
            return when {
                r.kind in MINOR -> 1.35
                r.name.isBlank() -> 1.15
                else -> 1.0
            }
        }
        val penalized = HashSet<Long>()
        fun key(a: Int, b: Int) = minOf(a, b).toLong() * 10_000_000L + maxOf(a, b)
        val paths = ArrayList<List<Int>>()
        fun accept(p: List<Int>?) {
            if (p == null || p.size < 2) return
            val edges = (0 until p.size - 1).map { key(p[it], p[it + 1]) }.toSet()
            // A clearly different route: less than 80 percent shared with any route found so far.
            val same = paths.any { q ->
                val qe = (0 until q.size - 1).map { key(q[it], q[it + 1]) }.toSet()
                edges.intersect(qe).size >= 0.8 * minOf(edges.size, qe.size)
            }
            if (!same) paths.add(p)
            edges.forEach { penalized.add(it) }
        }
        accept(astar(g, start.first, end.first) { _, e -> e.length })
        accept(astar(g, start.first, end.first) { _, e -> e.length * ease(e) })
        if (max > 1) repeat(4) {
            accept(astar(g, start.first, end.first) { u, e -> e.length * ease(e) * (if (key(u, e.to) in penalized) 1.8 else 1.0) })
        }
        if (paths.isEmpty()) return emptyList()
        val built = paths.map { buildRoute(g, roads, it, from, to, start.second, end.second, mode) }
        val shortest = built.minOf { it.distanceMeters }
        val ok = built.filter { it.distanceMeters <= shortest * 1.5 + 100 }.sortedBy { it.score }.take(max)
        if (ok.size == 1) return listOf(ok[0].copy(label = "only route"))
        val minTurns = ok.minOf { it.turns }
        return ok.mapIndexed { i, r ->
            r.copy(label = when {
                i == 0 -> "easiest"
                r.distanceMeters <= shortest + 1 -> "shortest"
                r.turns == minTurns -> "fewest turns"
                else -> "another way"
            })
        }
    }

    private fun pedestrianAllowed(road: DownloadedRoad): Boolean = isPedestrianAccessAllowed(road)

    private fun coordinateKey(lat: Double, lon: Double, layer: String) =
        String.format(Locale.US, "%.7f,%.7f,%s", lat, lon, layer)

    private fun topologyKeys(road: DownloadedRoad): List<String> =
        if (road.nodeIdsVerified) road.nodeIds.map { "osm:$it" }
        else road.points.map { coordinateKey(it[0], it[1], roadLayer(road)) }

    private fun buildGraph(roads: List<DownloadedRoad>, mode: TravelMode): Pair<Graph, List<IntArray>> {
        val graph = Graph()
        val roadNodes = List(roads.size) { IntArray(roads[it].points.size) }
        // Load verified nodes first. A legacy coordinate can join only one unambiguous node on that level.
        for (verified in listOf(true, false)) {
            roads.forEachIndexed { index, road ->
                if (road.nodeIdsVerified == verified) {
                    val layer = roadLayer(road)
                    road.points.forEachIndexed { i, point ->
                        val id = if (verified) road.nodeIds.getOrNull(i) else null
                        roadNodes[index][i] = graph.node(LatLon(point[0], point[1]), layer, id)
                    }
                }
            }
        }
        roads.forEachIndexed { index, road ->
            val nodes = roadNodes[index]
            for (i in 1 until nodes.size) addDirectedEdge(graph, nodes[i - 1], nodes[i], index, road, mode)
        }
        return graph to roadNodes
    }

    private fun addDirectedEdge(graph: Graph, a: Int, b: Int, index: Int, road: DownloadedRoad, mode: TravelMode) {
        if (a == b) return
        val direction = roadDirection(road, mode)
        if (direction < 0) graph.addEdge(b, a, index, true)
        else graph.addEdge(a, b, index, direction > 0)
    }

    private data class SegmentPosition(val road: Int, val segment: Int, val fraction: Double, val point: LatLon, val distance: Double)

    private fun nearestSegment(roads: List<DownloadedRoad>, p: LatLon): SegmentPosition? {
        var best: SegmentPosition? = null
        val k = kotlin.math.cos(Math.toRadians(p.lat))
        roads.forEachIndexed { ri, road ->
            road.points.zipWithNext().forEachIndexed { i, (a, b) ->
                val d = Geo.distanceToSegment(p.lat, p.lon, a[0], a[1], b[0], b[1])
                if (d < (best?.distance ?: Double.MAX_VALUE)) {
                    val dy = b[0] - a[0]
                    val dx = (b[1] - a[1]) * k
                    val squaredLength = dx * dx + dy * dy
                    val fraction = if (squaredLength == 0.0) 0.0 else
                        (((p.lon - a[1]) * k * dx + (p.lat - a[0]) * dy) / squaredLength).coerceIn(0.0, 1.0)
                    best = SegmentPosition(ri, i, fraction, LatLon(a[0] + fraction * dy, a[1] + fraction * (b[1] - a[1])), d)
                }
            }
        }
        return best
    }

    /** Connect projections only along their own segment, including two stops on the same one-way segment. */
    private fun addSnaps(graph: Graph, roads: List<DownloadedRoad>, roadNodes: List<IntArray>,
                         positions: List<SegmentPosition>, mode: TravelMode): List<Pair<Int, Double>> {
        val result = MutableList(positions.size) { -1 to Double.MAX_VALUE }
        for ((segment, indices) in positions.indices.groupBy { positions[it].let { p -> p.road to p.segment } }) {
            val (road, part) = segment
            val start = roadNodes[road][part]
            val end = roadNodes[road][part + 1]
            var previous = start
            var fraction = 0.0
            for (i in indices.sortedBy { positions[it].fraction }) {
                val snap = positions[i]
                val node = when {
                    snap.fraction <= 1e-10 -> start
                    snap.fraction >= 1.0 - 1e-10 -> end
                    kotlin.math.abs(snap.fraction - fraction) <= 1e-10 -> previous
                    else -> graph.newNode(snap.point)
                }
                addDirectedEdge(graph, previous, node, road, roads[road], mode)
                result[i] = node to snap.distance
                previous = node
                fraction = snap.fraction
            }
            addDirectedEdge(graph, previous, end, road, roads[road], mode)
        }
        return result
    }

    private fun astar(g: Graph, s: Int, t: Int, weight: (Int, Edge) -> Double): List<Int>? {
        val dist = DoubleArray(g.nodes.size) { Double.MAX_VALUE }
        val prev = IntArray(g.nodes.size) { -1 }
        val goal = g.nodes[t]
        fun h(n: Int) = Geo.distance(g.nodes[n].lat, g.nodes[n].lon, goal.lat, goal.lon)
        val pq = PriorityQueue<Pair<Double, Int>>(compareBy { it.first })
        dist[s] = 0.0
        pq.add(h(s) to s)
        while (pq.isNotEmpty()) {
            val (_, u) = pq.poll()!!
            if (u == t) break
            for (e in g.adj[u]) {
                val nd = dist[u] + weight(u, e)
                if (nd < dist[e.to]) { dist[e.to] = nd; prev[e.to] = u; pq.add((nd + h(e.to)) to e.to) }
            }
        }
        if (dist[t] == Double.MAX_VALUE) return null
        val path = ArrayList<Int>()
        var c = t
        while (c != -1) { path.add(c); c = prev[c] }
        return path.reversed()
    }

    private fun bearing(a: LatLon, b: LatLon) = Geo.bearing(a.lat, a.lon, b.lat, b.lon)

    /** Bearing leaving/entering node [i] of [pts], measured over about 10 m to smooth small kinks. */
    private fun bearingOut(pts: List<LatLon>, i: Int): Double {
        var j = i + 1
        while (j < pts.size - 1 && Geo.distance(pts[i].lat, pts[i].lon, pts[j].lat, pts[j].lon) < 10) j++
        return bearing(pts[i], pts[minOf(j, pts.size - 1)])
    }
    private fun bearingIn(pts: List<LatLon>, i: Int): Double {
        var j = i - 1
        while (j > 0 && Geo.distance(pts[i].lat, pts[i].lon, pts[j].lat, pts[j].lon) < 10) j--
        return bearing(pts[maxOf(j, 0)], pts[i])
    }

    private fun turnWord(angle: Double): String? {
        // angle: signed change of direction, positive = right.
        val a = abs(angle)
        val side = if (angle > 0) "right" else "left"
        return when {
            a < 30 -> null
            a < 60 -> "keep slightly $side"
            a < 135 -> "turn $side"
            a < 165 -> "turn sharp $side"
            else -> "make a U-turn"
        }
    }

    private fun ordinal(n: Int) = when (n) { 1 -> "first"; 2 -> "second"; 3 -> "third"; 4 -> "fourth"; else -> "${n}th" }

    /** A saved or downloaded place within 25 m of a point, to use as a landmark. */
    private fun landmark(p: LatLon): String? {
        // Not the island's own name (a place called "Feeali" on Feeali is no landmark).
        val g = AppGraph
        fun simple(x: String) = x.lowercase().replace(Regex("[^a-z]"), "")
        val hit = g.store.nearest(p.lat, p.lon).asSequence().takeWhile { it.distance <= 25 }.firstOrNull { h ->
            val isl = g.islands.byKey(h.loc.islandKey) ?: g.shapes.extras.firstOrNull { it.key == h.loc.islandKey }
            !h.loc.name.startsWith("Unnamed") && (isl == null || (simple(h.loc.name) != simple(isl.name) && simple(h.loc.name) != simple(isl.originalName)))
        } ?: return null
        return hit.loc.name
    }

    private fun buildRoute(g: Graph, roads: List<DownloadedRoad>, path: List<Int>, from: LatLon, to: LatLon,
                           startSnap: Double, endSnap: Double, mode: TravelMode): Route {
        val pts = path.map { g.nodes[it] }
        val speed = if (mode == TravelMode.WALKING) WALK_MPS else DRIVE_MPS
        // Road of each path segment.
        val segRoad = (0 until path.size - 1).map { i -> g.adj[path[i]].firstOrNull { it.to == path[i + 1] }?.road ?: -1 }

        // Find maneuver points.
        data class Turn(val at: Int, val action: String, val sideRoads: Int)
        val turns = ArrayList<Turn>()
        var sideCountLeft = 0; var sideCountRight = 0
        var crossings = 0
        // Distance from the start to each point, and "keep straight where X turns" notes at points.
        val cum = DoubleArray(pts.size)
        for (i in 1 until pts.size) cum[i] = cum[i - 1] + Geo.distance(pts[i - 1].lat, pts[i - 1].lon, pts[i].lat, pts[i].lon)
        val bendNotes = ArrayList<Pair<Int, String>>()
        for (i in 1 until pts.size - 1) {
            val inB = bearingIn(pts, i); val outB = bearingOut(pts, i)
            val angle = -Geo.headingDifference(inB, outB) // positive = right turn
            val word = turnWord(angle)
            // Side roads at this node that we do not take (for "second road on the right").
            val node = path[i]
            val others = g.adj[node].filter { it.to != path[i - 1] && it.to != path[i + 1] }
            if (word == null) {
                // The road we were on turns away here while we keep straight onto another road.
                val prevRoad = segRoad.getOrNull(i - 1) ?: -1
                val prevName = roads.getOrNull(prevRoad)?.name.orEmpty()
                if (prevRoad >= 0 && prevName.isNotBlank() && segRoad.getOrNull(i) != prevRoad &&
                    roads.getOrNull(segRoad.getOrNull(i) ?: -1)?.name != prevName) {
                    others.firstOrNull { it.road == prevRoad || roads.getOrNull(it.road)?.name == prevName }?.let { e ->
                        val rel = -Geo.headingDifference(inB, bearing(pts[i], g.nodes[e.to]))
                        if (abs(rel) in 30.0..150.0) bendNotes.add(i to "where $prevName turns ${if (rel > 0) "right" else "left"}, keep straight")
                    }
                }
                val ourName = segRoad.getOrNull(i)?.let { roads.getOrNull(it)?.name }.orEmpty()
                if (others.any { e -> roads.getOrNull(e.road)?.let { it.kind in MAJOR && (it.name.isBlank() || it.name != ourName) } == true &&
                        (roads.getOrNull(segRoad.getOrNull(i) ?: -1)?.kind ?: "") !in MAJOR }) crossings++
                for (e in others) {
                    val ob = bearing(pts[i], g.nodes[e.to])
                    val rel = -Geo.headingDifference(inB, ob)
                    if (rel in 30.0..150.0) sideCountRight++ else if (rel in -150.0..-30.0) sideCountLeft++
                }
                continue
            }
            var action: String = word
            val isLeft = angle < 0
            val passed = if (isLeft) sideCountLeft else sideCountRight
            if ((word == "turn left" || word == "turn right") && passed >= 1) {
                action = "take the ${ordinal(passed + 1)} road on the ${if (isLeft) "left" else "right"}"
            }
            val roadName = segRoad.getOrNull(i)?.let { roads.getOrNull(it)?.name }.orEmpty()
            if (roadName.isNotBlank() && !action.startsWith("make")) action += if (action.startsWith("take")) ", $roadName" else " onto $roadName"
            landmark(pts[i])?.let { action += " at $it" }
            turns.add(Turn(i, action, sideCountLeft + sideCountRight))
            sideCountLeft = 0; sideCountRight = 0
        }

        val restSide = sideCountLeft + sideCountRight
        // Steps: departure, one per turn, arrival.
        val steps = ArrayList<RouteStep>()
        val cut = listOf(0) + turns.map { it.at } + listOf(pts.size - 1)
        for (s in 0 until cut.size - 1) {
            val a = cut[s]; val b = cut[s + 1]
            val poly = pts.subList(a, b + 1)
            var len = 0.0
            for (i in 0 until poly.size - 1) len += Geo.distance(poly[i].lat, poly[i].lon, poly[i + 1].lat, poly[i + 1].lon)
            if (s == 0) len += startSnap
            val roadName = segRoad.getOrNull(a)?.let { roads.getOrNull(it)?.name }.orEmpty()
            val action = if (s == 0) "head ${Geo.directionName(bearingOut(pts, 0))}" else turns[s - 1].action
            val maneuver = when {
                s == 0 -> "DEPART"
                action.contains("U-turn") -> "UTURN"
                action.contains("left") -> if (action.contains("slightly")) "TURN_SLIGHT_LEFT" else if (action.contains("sharp")) "TURN_SHARP_LEFT" else "TURN_LEFT"
                action.contains("right") -> if (action.contains("slightly")) "TURN_SLIGHT_RIGHT" else if (action.contains("sharp")) "TURN_SHARP_RIGHT" else "TURN_RIGHT"
                else -> "STRAIGHT"
            }
            steps.add(RouteStep(
                instruction = action.replaceFirstChar { it.uppercase() } + if (roadName.isNotBlank() && s == 0) " on $roadName" else "",
                spokenAction = action, maneuver = maneuver, roadName = roadName,
                distanceMeters = len, durationSeconds = len / speed,
                start = poly.first(), end = poly.last(), polyline = poly,
                sideRoads = if (s < turns.size) turns[s].sideRoads else restSide,
                notes = bendNotes.filter { it.first in (a + 1) until b }.map { (at, text) ->
                    val d = cum[at] - cum[a] + if (s == 0) startSnap else 0.0
                    "after about ${(d / 5).roundToInt().coerceAtLeast(1) * 5} meters, $text"
                }
            ))
        }
        // Final step: from the road to the destination itself.
        val endSide = run {
            val last = pts.last()
            val inB = bearingIn(pts, pts.size - 1)
            val toB = bearing(last, to)
            val rel = -Geo.headingDifference(inB, toB)
            val lateral = endSnap * abs(Math.sin(Math.toRadians(rel)))
            val deadEnd = g.adj[path.last()].size <= 1
            when {
                endSnap < 5 -> ""
                // Past the end of a road that stops: straight ahead, not beside it.
                deadEnd && abs(rel) <= 60 -> "ahead"
                // Within a few meters of the road line the side cannot be known from map positions.
                lateral < 6 -> ""
                rel > 20 && rel < 160 -> "right"
                rel < -20 && rel > -160 -> "left"
                else -> ""
            }
        }
        steps.add(RouteStep(
            instruction = "Arrive at destination" + when (endSide) { "" -> ""; "ahead" -> ", straight ahead"; else -> ", on your $endSide" },
            destinationSide = endSide, spokenAction = "arrive", maneuver = "ARRIVE", roadName = "",
            distanceMeters = endSnap, durationSeconds = endSnap / speed,
            start = pts.last(), end = to, polyline = listOf(pts.last(), to)
        ))
        val total = steps.sumOf { it.distanceMeters }
        // The road most of the route is on, and how much of it is on small lanes and paths.
        val byRoad = HashMap<String, Double>()
        var minor = 0.0
        for (i in 0 until pts.size - 1) {
            val r = roads.getOrNull(segRoad[i]) ?: continue
            val d = Geo.distance(pts[i].lat, pts[i].lon, pts[i + 1].lat, pts[i + 1].lon)
            if (r.name.isNotBlank()) byRoad[r.name] = (byRoad[r.name] ?: 0.0) + d
            if (r.kind in MINOR || r.name.isBlank()) minor += d
        }
        val main = byRoad.maxByOrNull { it.value }?.takeIf { it.value >= total * 0.3 }?.key.orEmpty()
        val score = total + 40.0 * turns.size + 80.0 * crossings + 0.35 * minor
        return Route(steps, total, total / speed, "", "Offline", turns = turns.size, crossings = crossings, mainRoad = main, score = score)
    }
}

internal fun isPedestrianAccessAllowed(road: DownloadedRoad): Boolean {
    val tags = road.tags
    val highway = road.kind.ifBlank { tags["highway"].orEmpty() }
    val foot = tags["foot"]?.lowercase()
    val access = tags["access"]?.lowercase()
    val accessOverride = foot in setOf("yes", "designated", "permissive")
    if (highway in setOf("motorway", "motorway_link", "construction", "proposed", "raceway")) return false
    if (foot in setOf("no", "private") || (access in setOf("no", "private") && !accessOverride)) return false
    return true
}

internal fun isMotorAccessAllowed(road: DownloadedRoad): Boolean {
    val tags = road.tags
    val highway = road.kind.ifBlank { tags["highway"].orEmpty() }
    if (highway in setOf("footway", "path", "steps", "pedestrian", "cycleway", "bridleway", "corridor", "platform",
            "construction", "proposed", "raceway")) return false
    val access = tags["motorcar"] ?: tags["motor_vehicle"] ?: tags["vehicle"] ?: tags["access"]
    return access?.lowercase() !in setOf("no", "private", "agricultural", "forestry")
}

internal fun roadDirection(road: DownloadedRoad, mode: TravelMode): Int {
    val tag = if (mode == TravelMode.WALKING) road.tags["oneway:foot"] else
        road.tags["oneway:motorcar"] ?: road.tags["oneway:motor_vehicle"] ?: road.tags["oneway"]
    return when (tag?.lowercase()) {
        "-1", "reverse" -> -1
        "yes", "1", "true" -> 1
        "no", "0", "false" -> 0
        else -> if (mode == TravelMode.DRIVING && (road.oneway || road.tags["junction"] == "roundabout")) 1 else 0
    }
}

internal fun roadLayer(road: DownloadedRoad): String = road.tags["layer"] ?: when {
    road.tags["bridge"]?.let { it != "no" } == true -> "1"
    road.tags["tunnel"]?.let { it != "no" } == true -> "-1"
    else -> "0"
}
