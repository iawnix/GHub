package dev.remotegpt.app

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.app.LocaleManager
import androidx.annotation.StringRes
import androidx.annotation.PluralsRes
import android.content.res.Resources
import androidx.appcompat.app.AppCompatDelegate

/** Local UI and operation messages share the same per-app Android locale. */
internal object AppStrings {
    private data class LocaleSnapshot(
        val appLocaleTags: String,
        val systemLocaleTags: String,
        val resources: Resources,
    )

    @Volatile private var application: Context? = null
    @Volatile private var cached: LocaleSnapshot? = null

    fun initialize(context: Context) {
        synchronized(this) {
            application = context.applicationContext
            cached = null
        }
    }

    private fun currentAppLocaleTags(context: Context): String {
        val compat = AppCompatDelegate.getApplicationLocales()
        if (!compat.isEmpty) return compat.toLanguageTags()
        if (Build.VERSION.SDK_INT >= 33) {
            val locales = context.getSystemService(LocaleManager::class.java).applicationLocales
            if (!locales.isEmpty) return locales.toLanguageTags()
        }
        return ""
    }

    private fun resources(): Resources? {
        val context = application ?: return null
        val appTags = currentAppLocaleTags(context)
        val systemTags = context.resources.configuration.locales.toLanguageTags()
        val hit = cached
        if (hit != null && hit.appLocaleTags == appTags && hit.systemLocaleTags == systemTags) {
            return hit.resources
        }
        return synchronized(this) {
            val latest = cached
            if (latest != null && latest.appLocaleTags == appTags && latest.systemLocaleTags == systemTags) {
                return@synchronized latest.resources
            }
            val res = if (appTags.isEmpty()) {
                context.resources
            } else {
                val configuration = Configuration(context.resources.configuration)
                configuration.setLocales(android.os.LocaleList.forLanguageTags(appTags))
                context.createConfigurationContext(configuration).resources
            }
            cached = LocaleSnapshot(appTags, systemTags, res)
            res
        }
    }
    fun get(@StringRes id: Int, vararg args: Any?): String = resources()?.getString(id, *args).orEmpty()
    fun quantity(@PluralsRes id: Int, count: Int, vararg args: Any?): String =
        resources()?.getQuantityString(id, count, *args).orEmpty()
}

internal fun tr(@StringRes id: Int, vararg args: Any?): String = AppStrings.get(id, *args)
internal fun trq(@PluralsRes id: Int, count: Int): String = AppStrings.quantity(id, count, count)
