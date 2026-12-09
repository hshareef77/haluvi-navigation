package mv.haluvi.navigation.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.net.Http
import org.json.JSONObject

/** Independent public RTL requests. No account, API secret or phone position is sent. */
class RtlLiveBusClient {
    suspend fun positions(routeCode: String): List<LiveBus> = withContext(Dispatchers.IO) {
        LiveBusParser.buses(request("booking/v1/bus/livecoordinates", routeCode))
    }
    suspend fun arrivals(routeCode: String): List<BusArrival> = withContext(Dispatchers.IO) {
        LiveBusParser.arrivals(request("gps-engine/eta/all-stops-of-route", routeCode), routeCode)
    }
    private fun request(path: String, routeCode: String): String {
        require(routeCode.matches(Regex("[0-9]{1,12}")))
        return Http.post("$BASE/$path", JSONObject().put("routeCode", routeCode).toString(),
            "application/json", connectMs = 8000, readMs = 10000)
    }
    companion object { private const val BASE = "https://bo.rtl.mv:4455/maldives/api" }
}
