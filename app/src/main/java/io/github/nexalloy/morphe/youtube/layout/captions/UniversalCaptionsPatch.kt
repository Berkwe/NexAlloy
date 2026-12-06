@file:Suppress("DEPRECATION")

package io.github.nexalloy.morphe.youtube.layout.captions

import android.content.Context
import app.morphe.extension.shared.Utils
import app.morphe.extension.shared.settings.Setting
import io.github.nexalloy.morphe.shared.misc.settings.preference.SwitchPreference
import io.github.nexalloy.morphe.youtube.misc.settings.PreferenceScreen
import io.github.nexalloy.hookMethod
import io.github.nexalloy.morphe.youtube.shared.hookVideoStarted
import io.github.nexalloy.morphe.youtube.shared.startVideoInformerPatch
import io.github.nexalloy.patch
import java.lang.ref.WeakReference
import java.util.Locale
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit

/** Native templates only: no tracks or menu entries are fabricated for empty lists. */
val UniversalCaptions = patch(
    name = "Universal captions",
    description = "Adds native auto-translate targets using existing caption templates.",
) {
    val languageField = ::universalLanguageField.field
    val vssField = ::universalVssField.field
    val urlField = ::universalUrlField.field
    val labelField = ::universalLabelField.field
    val constructor = UniversalCaptionTrackBuilderCopyConstructorFingerprint.constructor
    val build = UniversalCaptionTrackBuilderBuildFingerprint.method
    val setLanguage = universalLanguageSetter.method
    val setUrl = universalUrlSetter.method
    val setVss = universalVssSetter.method
    require(setOf(setLanguage, setUrl, setVss).size == 3) { "Caption builder setters must be distinct" }
    require(constructor.parameterTypes.single() == build.returnType)
    require(labelField.declaringClass == constructor.declaringClass)

    PreferenceScreen.PLAYER.addPreferences(
        SwitchPreference("nexalloy_universal_captions", tag = android.preference.SwitchPreference::class.java)
    )

    val prefs = Utils.getContext().getSharedPreferences(Setting.preferences.name, Context.MODE_PRIVATE)
    fun enabled() = prefs.getBoolean("nexalloy_universal_captions", false)
    val getter = UniversalCaptionTracksManagerAutoTranslateTracksFingerprint.method
    val pending = CaptionPreloadState()
    val worker = ScheduledThreadPoolExecutor(1) { task ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            task.run()
        }, "NexAlloy-Captions")
    }.apply { removeOnCancelPolicy = true }
    dependsOn(startVideoInformerPatch)

    fun scheduleWarmup() {
        synchronized(pending) {
            pending.task?.cancel(false)
            if (!enabled()) return
            pending.task = worker.schedule({
                val manager = synchronized(pending) { pending.manager?.get() } ?: return@schedule
                if (enabled()) runCatching { getter.invoke(manager) }
            }, 250, TimeUnit.MILLISECONDS)
        }
    }

    getter.declaringClass.declaredConstructors.forEach { managerConstructor ->
        managerConstructor.hookMethod {
            after { param ->
                if (!param.hasThrowable()) {
                    synchronized(pending) {
                        pending.manager = WeakReference(requireNotNull(param.thisObject))
                        pending.cached = null
                    }
                    scheduleWarmup()
                }
            }
        }
    }
    hookVideoStarted { scheduleWarmup() }

    getter.hookMethod {
        after { param ->
            if (param.hasThrowable() || !enabled()) return@after
            val original = param.result as? List<*> ?: return@after
            if (original.isEmpty() || original.any { it == null }) return@after
            @Suppress("UNCHECKED_CAST")
            val tracks = original as List<Any>
            try {
                // Compare native identity including URL bytes; never reuse an old video's tracks.
                val snapshot = tracks.map { track ->
                    val builder = constructor.newInstance(track)
                    UniversalTranslations.Track(languageField.get(builder) as String,
                        urlField.get(track) as String, vssField.get(builder) as String)
                }
                val locale = Locale.getDefault()
                val cached = synchronized(pending) { pending.cached }?.takeIf {
                    it.manager.get() === param.thisObject && it.native == snapshot && it.locale == locale
                }
                if (cached != null) {
                    param.result = ArrayList(cached.expanded)
                    return@after
                }
                val byIdentity = java.util.IdentityHashMap<Any, UniversalTranslations.Track>()
                tracks.forEachIndexed { index, track -> byIdentity[track] = snapshot[index] }
                val expanded = UniversalTranslations.expand(tracks, read = { track ->
                    byIdentity[track] ?: constructor.newInstance(track).let { builder ->
                        UniversalTranslations.Track(languageField.get(builder) as String,
                            urlField.get(track) as String, vssField.get(builder) as String)
                    }
                }, copy = { track, translation, label ->
                    val builder = constructor.newInstance(track)
                    setLanguage.invoke(builder, translation.code)
                    setUrl.invoke(builder, translation.url)
                    setVss.invoke(builder, translation.vss)
                    labelField.set(builder, label)
                    requireNotNull(build.invoke(builder))
                }, locale = locale)
                if (expanded !== original) {
                    synchronized(pending) {
                        if (pending.manager?.get() === param.thisObject) {
                            pending.cached = CachedCaptions(WeakReference(requireNotNull(param.thisObject)), snapshot, locale, expanded.toList())
                        }
                    }
                    param.result = ArrayList(expanded)
                }
            } catch (_: Exception) {
                // Leave the native result unchanged if a runtime binding fails.
            }
        }
    }
}

private class CaptionPreloadState {
    var manager: WeakReference<Any>? = null
    var task: java.util.concurrent.Future<*>? = null
    var cached: CachedCaptions? = null
}

private data class CachedCaptions(
    val manager: WeakReference<Any>,
    val native: List<UniversalTranslations.Track>,
    val locale: Locale,
    val expanded: List<Any>,
)
