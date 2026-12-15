package mv.haluvi.navigation.transport

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import mv.haluvi.navigation.net.Http
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** Independent public RTL requests. No account, API secret or phone position is sent. */
class RtlLiveBusClient {
    suspend fun positions(routeCode: String): List<LiveBus> =
        withContext(Dispatchers.Default) { LiveBusParser.buses(request("booking/v1/bus/livecoordinates", routeCode)) }

    suspend fun arrivals(routeCode: String): List<BusArrival> =
        withContext(Dispatchers.Default) { LiveBusParser.arrivals(request("gps-engine/eta/all-stops-of-route", routeCode), routeCode) }

    private suspend fun request(path: String, routeCode: String): String {
        require(routeCode.matches(Regex("[0-9]{1,12}")))
        return requests.computeIfAbsent("$path:$routeCode") { Mutex() }.withLock {
            concurrency.withPermit {
                withContext(Dispatchers.IO) {
                    Http.post("$BASE/$path", JSONObject().put("routeCode", routeCode).toString(),
                        "application/json", connectMs = 8000, readMs = 10000)
                }
            }
        }
    }

    companion object {
        private const val BASE = "https://bo.rtl.mv:4455/maldives/api"
        private val requests = ConcurrentHashMap<String, Mutex>()
        private val concurrency = Semaphore(4)
    }
}
