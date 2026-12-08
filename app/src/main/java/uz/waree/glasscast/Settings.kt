package uz.waree.glasscast

import android.content.Context
import com.meta.wearable.dat.camera.types.VideoQuality

enum class Platform(val label: String, val baseUrl: String) {
    TWITCH("Twitch", "rtmp://live.twitch.tv/app/"),
    YOUTUBE("YouTube", "rtmp://a.rtmp.youtube.com/live2/"),
    CUSTOM("Свой RTMP", "");

    /** Full ingest URL for a stream key (for CUSTOM the "key" is the whole URL). */
    fun url(key: String): String = if (this == CUSTOM) key.trim() else baseUrl + key.trim()
}

/**
 * Glasses source quality + what we encode. Output sizes are multiples of 16 where possible,
 * since some hardware H.264 encoders reject odd sizes.
 */
enum class Quality(
    val label: String,
    val glasses: VideoQuality,
    val fps: Int,
    val outShort: Int,
    val outLong: Int,
    val bitrate: Int,
) {
    HIGH("720p", VideoQuality.HIGH, 24, 720, 1280, 3_500_000),
    MEDIUM("504p", VideoQuality.MEDIUM, 24, 576, 1024, 2_200_000),
    LOW("360p", VideoQuality.LOW, 15, 360, 640, 1_000_000);

    fun width(landscape: Boolean) = if (landscape) outLong else outShort
    fun height(landscape: Boolean) = if (landscape) outShort else outLong
}

class Settings(context: Context) {
    private val p = context.getSharedPreferences("glasscast", Context.MODE_PRIVATE)

    var platform: Platform
        get() = runCatching { Platform.valueOf(p.getString("platform", null)!!) }.getOrDefault(Platform.TWITCH)
        set(v) = p.edit().putString("platform", v.name).apply()

    var quality: Quality
        get() = runCatching { Quality.valueOf(p.getString("quality", null)!!) }.getOrDefault(Quality.HIGH)
        set(v) = p.edit().putString("quality", v.name).apply()

    var landscape: Boolean
        get() = p.getBoolean("landscape", false)
        set(v) = p.edit().putBoolean("landscape", v).apply()

    var glassesMic: Boolean
        get() = p.getBoolean("glassesMic", false)
        set(v) = p.edit().putBoolean("glassesMic", v).apply()

    fun key(platform: Platform): String = p.getString("key_${platform.name}", "") ?: ""
    fun setKey(platform: Platform, key: String) = p.edit().putString("key_${platform.name}", key).apply()
}
