package io.github.nexalloy.ondemand

import android.app.Application
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class OnDemandApplication : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        scope.launch {
            val cleared = runCatching {
                OnDemandCache.clearIfBootChanged(this@OnDemandApplication)
            }.getOrDefault(false)
            if (cleared) OnDemandController.cacheChanged()
        }
    }
}
