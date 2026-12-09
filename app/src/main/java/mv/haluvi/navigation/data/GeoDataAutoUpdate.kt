package mv.haluvi.navigation.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/** Keeps first-run and scheduled source refreshes on Wi-Fi unless the user opts in to mobile data. */
object GeoDataAutoUpdate {
    fun canUseNetwork(context: Context, allowMetered: Boolean): Boolean {
        val manager = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = manager.activeNetwork ?: return false
        val caps = manager.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) &&
            (allowMetered || caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
    }
}
