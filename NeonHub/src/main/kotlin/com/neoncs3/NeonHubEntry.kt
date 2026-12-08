package com.neoncs3

import android.content.Context
import android.util.Log
import android.widget.Toast
import com.lagradost.cloudstream3.MainActivity
import com.lagradost.cloudstream3.plugins.CloudstreamPlugin
import com.lagradost.cloudstream3.plugins.Plugin
import com.neoncs3.xtreamiptv.XtreamProfileStore

/**
 * Unified CloudStream entry point.
 *
 * Each website remains its own MainAPI provider, so site-specific catalog,
 * episode parsing, subtitles and playback logic stay separate.
 */
@CloudstreamPlugin
class NeonHubPlugin : Plugin() {
    override fun load(context: Context) {
        super.load(context)

        // Keep Xtream profiles in the same app-private store when accessed from NeonHub.
        XtreamProfileStore.initialize(context.applicationContext)

        // Register every source once; NeonHubController changes the live registry.
        NeonHubController.install(this)

        // Keep provider-specific extractors registered by the standalone plugins.
        registerExtractorAPI(PixelDrain())
        registerExtractorAPI(WebDramaTurkeyExtractor())

        // Register shared host extractors used by bundled website providers.
        registerExtractorAPI(HubCloud())
        registerExtractorAPI(VCloud())
        registerExtractorAPI(GDLink())
        registerExtractorAPI(GDFlixApp())
        registerExtractorAPI(GdFlix1())
        registerExtractorAPI(GdFlix2())
        registerExtractorAPI(GDFlixNet())
        registerExtractorAPI(GDFlix())
        registerExtractorAPI(fastdlserver())
        registerExtractorAPI(Hubdrive())
        registerExtractorAPI(Driveseed())
        registerExtractorAPI(Driveleech())
        registerExtractorAPI(Howblogs())
        registerExtractorAPI(Wootly())
        registerExtractorAPI(Gofile())
        registerExtractorAPI(Videostr())
        registerExtractorAPI(Streameeeeee())
        registerExtractorAPI(PpzjYoutube())
        registerExtractorAPI(Asianload())
        registerExtractorAPI(Embedload())
        registerExtractorAPI(FlixCloud())
        registerExtractorAPI(VibePlayer())
        registerExtractorAPI(Bibiemb())
        registerExtractorAPI(Vivibebe())
        registerExtractorAPI(Playmogo())
        registerExtractorAPI(Otakuvid())
        registerExtractorAPI(Otakuhg())
        registerExtractorAPI(MegaPlay())
        registerExtractorAPI(Vidtube())
        registerExtractorAPI(Vidwish())
        registerExtractorAPI(Modiplay())
        registerExtractorAPI(Iqsmartgames())
        registerExtractorAPI(Minochinos())
        registerExtractorAPI(Hblinks())
        registerExtractorAPI(HdStream4u())
        registerExtractorAPI(Hubstream())

        this.openSettings = { ctx: Context ->
            val applyChanges: () -> Unit = {
                NeonHubController.applySettings()
                MainActivity.reloadHomeEvent.invoke(true)
            }
            try {
                NeonHubSettings.showSettingsDialog(ctx, this@NeonHubPlugin.resources, applyChanges)
            } catch (error: Throwable) {
                Log.e("NeonHub", "Özel ayarlar penceresi açılamadı; basit ayarlar açılıyor.", error)
                try {
                    NeonHubSettings.showFallbackSettingsDialog(ctx, applyChanges)
                } catch (fallbackError: Throwable) {
                    Log.e("NeonHub", "NeonHub ayar penceresi açılamadı.", fallbackError)
                    Toast.makeText(ctx, "NeonHub ayarları açılamadı: ${fallbackError.javaClass.simpleName}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}
