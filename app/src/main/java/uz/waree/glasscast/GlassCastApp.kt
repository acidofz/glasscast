package uz.waree.glasscast

import android.app.Application

class GlassCastApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // The DAT SDK itself is initialized in MainActivity, only after the Bluetooth
        // permission is granted: if it starts without it, it never discovers the glasses.
        StreamController.init(this)
    }
}
