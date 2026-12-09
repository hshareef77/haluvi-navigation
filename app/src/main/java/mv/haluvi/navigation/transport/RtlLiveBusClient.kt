package mv.haluvi.navigation.transport

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import mv.haluvi.navigation.net.Http
import org.json.JSONObject

/** Public RTL route tracking, with no account, API secret or phone position sent.
 * Calls only the selected route. Stop coordinates and timetables remain offline. */
class RtlLiveBusClient {
    suspend fun fetch(routeCode: String, clock: () -> Long): LiveBusSnapshot = coroutineScope {
        require(routeCode.matches(Regex("[0-9]{1,12}")))
        val body = JSONObject().put("routeCode", routeCode).toString()
        val positions = async(Dispatchers.IO) {
            LiveBusParser.buses(Http.post("$BASE/booking/v1/bus/livecoordinates", body,
                "application/json", connectMs = 8000, readMs = 10000))
        }
        val estimates = async(Dispatchers.IO) {
            try {
                LiveBusParser.arrivals(Http.post("$BASE/gps-engine/eta/all-stops-of-route", body,
                    "application/json", connectMs = 8000, readMs = 10000), routeCode)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { null }
        }
        val buses = positions.await()
        // This is reception time, not a bus GPS-fix timestamp (RTL does not provide one).
        val receivedAt = clock()
        val arrivals = estimates.await()
        LiveBusSnapshot(buses, arrivals ?: emptyList(), receivedAt, arrivals != null)
    }

    companion object { private const val BASE = "https://bo.rtl.mv:4455/maldives/api" }
}
