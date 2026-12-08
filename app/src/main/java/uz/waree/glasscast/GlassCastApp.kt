package uz.waree.glasscast

import android.app.Application
import android.util.Log
import com.meta.wearable.dat.core.Wearables

class GlassCastApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Wearables.initialize(this)
            .onFailure { error, _ -> Log.e(TAG, "DAT init failed: ${error.description}") }
        StreamController.init(this)
    }

    companion object {
        const val TAG = "GlassCast"
    }
}
