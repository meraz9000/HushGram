package com.pixelroot.hushgram.xposed

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.content.res.Resources
import android.content.res.TypedArray
import android.graphics.Typeface
import android.location.Location
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.Display
import android.view.SurfaceControl
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.view.Window
import app.hushgram.extension.instagram.direct.MessagesLock
import app.hushgram.extension.instagram.direct.ScreenshotBlock
import app.hushgram.extension.instagram.download.ReelDownload
import app.hushgram.extension.instagram.media.HdrBoost
import app.hushgram.extension.instagram.misc.AccentColor
import app.hushgram.extension.instagram.misc.ExternalBrowser
import app.hushgram.extension.instagram.misc.Fonts
import app.hushgram.extension.instagram.misc.LinkCleaner
import app.hushgram.extension.instagram.misc.NotificationGroups
import app.hushgram.extension.instagram.misc.SpoofLocation
import app.hushgram.extension.instagram.settings.SettingsEntry
import app.hushgram.extension.shared.Utils
import com.pixelroot.hushgram.HushGramVectorConfig
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Executable
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

/**
 * Native Vector (`libxposed` API 101/102) framework & resource-replacement hooks.
 *
 * Replaces:
 * 1. All 387 Android framework call-site rewrites from HushGram's Morphe patches
 *    (ShortcutManager, Window flags, Clipboard/Share/Intent link cleaning, Location spoofing,
 *    Notification grouping, HDR headroom/display suppression) — running natively in ART!
 * 2. Morphe resource & manifest patches that previously required rebuilding/re-signing the APK:
 *    - Pure Black Dark Mode (styles.xml + Compose BasePrismColors/BasePrismColorsV2 `<clinit>`)
 *    - Accent Color (Resources/TypedArray color & ColorStateList + Compose palettes)
 *    - Remove Advertising ID (GMS AdvertisingIdClient + Android AdServices + permission checks)
 * 3. Bootstrap lifecycle hooks (`InstagramAppShell.onCreate`, `InstagramMainActivity.onNewIntent`,
 *    `MergedFeedsActionBar.<init>`, `BrowserLiteInMainProcessIGActivity`, `X.01iQ.<clinit>`).
 */
object FrameworkRuntimeHooks {
    private const val TAG = "HushGramFrameworkHooks"

    private const val GUARD_SHORTCUT = 1 shl 0
    private const val GUARD_WINDOW_FLAGS = 1 shl 1
    private const val GUARD_CLIPBOARD = 1 shl 2
    private const val GUARD_CHOOSER = 1 shl 3
    private const val GUARD_START_ACTIVITY = 1 shl 4
    private const val GUARD_LOCATION = 1 shl 5
    private const val GUARD_NOTIFICATION = 1 shl 6
    private const val GUARD_HDR = 1 shl 7
    private const val GUARD_RESOURCES = 1 shl 8
    private const val GUARD_LOGO_PRESS = 1 shl 9
    private const val GUARD_REEL_ROW = 1 shl 10

    private val reelSheetsWithDownload = Collections.synchronizedMap(WeakHashMap<Any, Boolean>())

    private const val PRISM_BLACK_INT = 0xFF0C1014.toInt()
    private const val PRISM_SHEET_DARK_INT = 0xFF191C1F.toInt()
    private const val PRISM_STORY_DARK_INT = 0xFF25292E.toInt()
    private const val PURE_BLACK_INT = 0xFF000000.toInt()

    private const val PRISM_BLACK_COMPOSE_LONG = 0xFF0C1014L shl 32
    private const val PURE_BLACK_COMPOSE_LONG = 0xFF000000L shl 32

    private val AD_PERMISSIONS = setOf(
        "com.google.android.gms.permission.AD_ID",
        "android.permission.ACCESS_ADSERVICES_AD_ID",
        "android.permission.ACCESS_ADSERVICES_ATTRIBUTION",
    )

    private val SHIM_HOSTS = setOf(
        "l.instagram.com",
        "l.facebook.com",
        "l.alpha.facebook.com",
        "lm.alpha.facebook.com",
    )

    private val guardBits = ThreadLocal.withInitial { 0 }

    private inline fun <T> nonReentrant(bit: Int, fallback: () -> T, block: () -> T): T {
        val cur = guardBits.get() ?: 0
        if ((cur and bit) != 0) return fallback()
        guardBits.set(cur or bit)
        return try {
            block()
        } finally {
            guardBits.set(cur)
        }
    }

    fun install(
        xposed: XposedInterface,
        appClassLoader: ClassLoader,
        configProvider: () -> HushGramVectorConfig,
        handles: MutableList<XposedInterface.HookHandle>,
    ): Int {
        var installed = 0

        fun hookSafe(label: String, exec: Executable?, interceptor: XposedInterface.Hooker) {
            if (exec == null) return
            runCatching {
                handles += xposed.hook(exec)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(interceptor)
                installed++
            }.onFailure { t ->
                xposed.log(Log.WARN, TAG, "Skip hook $label: ${t.message}")
            }
        }

        fun hookClinitSafe(label: String, clazz: Class<*>?, interceptor: XposedInterface.Hooker) {
            if (clazz == null) return
            runCatching {
                handles += xposed.hookClassInitializer(clazz)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .intercept(interceptor)
                installed++
            }.onFailure { t ->
                xposed.log(Log.WARN, TAG, "Skip clinit hook $label: ${t.message}")
            }
        }

        fun loadClass(name: String): Class<*>? =
            runCatching { Class.forName(name, false, appClassLoader) }.getOrNull()

        fun declaredMethod(clazz: Class<*>?, name: String, vararg params: Class<*>): Executable? =
            clazz?.let { runCatching { it.getDeclaredMethod(name, *params) }.getOrNull() }

        // -----------------------------------------------------------------------------------------
        // 1. Bootstrap & HushGram Settings Entry
        // -----------------------------------------------------------------------------------------
        val appShell = loadClass("com.instagram.app.InstagramAppShell")
        val appOnCreate = declaredMethod(appShell, "onCreate")
            ?: declaredMethod(Application::class.java, "onCreate")
        hookSafe("InstagramAppShell.onCreate", appOnCreate) { chain ->
            val app = chain.thisObject as? Application
            if (app != null) {
                runCatching { Utils.setContext(app) }
                    .onFailure { xposed.log(Log.WARN, TAG, "Utils.setContext failed", it) }
            }
            val res = chain.proceed()
            if (app != null) {
                runCatching { SettingsEntry.onApplicationCreate(app) }
                    .onFailure { xposed.log(Log.WARN, TAG, "SettingsEntry.onApplicationCreate failed", it) }
            }
            res
        }

        val mainActivity = loadClass("com.instagram.mainactivity.InstagramMainActivity")
        hookSafe(
            "InstagramMainActivity.onNewIntent",
            declaredMethod(mainActivity, "onNewIntent", Intent::class.java),
        ) { chain ->
            val activity = chain.thisObject as? Activity
            val intent = chain.getArg(0) as? Intent
            if (activity != null && intent != null) {
                runCatching { SettingsEntry.onNewIntent(activity, intent) }
            }
            chain.proceed()
        }

        // Classic Home header logo long press (`MainFeedActionBar` -> `ActionBarTitleViewSwitcher`)
        val titleViewSwitcher = loadClass("com.instagram.actionbar.ActionBarTitleViewSwitcher")
        if (titleViewSwitcher != null) {
            hookSafe(
                "View.setOnLongClickListener(ActionBarTitleViewSwitcher)",
                declaredMethod(View::class.java, "setOnLongClickListener", View.OnLongClickListener::class.java),
            ) { chain ->
                val self = chain.thisObject as? View
                if (self == null || !titleViewSwitcher.isInstance(self)) {
                    return@hookSafe chain.proceed()
                }
                nonReentrant(GUARD_LOGO_PRESS, { chain.proceed() }) {
                    SettingsEntry.setLogoLongClickListener(self, chain.getArg(0) as? View.OnLongClickListener)
                    null
                }
            }
        }

        // Newer Home header logo long press (MergedFeedsActionBar.<init>)
        val mergedActionBar = loadClass("com.instagram.homecoming.feeds.mergedfeed.actionbar.MergedFeedsActionBar")
        if (mergedActionBar != null) {
            for (ctor in mergedActionBar.declaredConstructors) {
                hookSafe("MergedFeedsActionBar.<init>", ctor) { chain ->
                    val res = chain.proceed()
                    val view = chain.thisObject as? View
                    if (view != null) {
                        runCatching { attachLogoLongPress(view) }
                    }
                    res
                }
            }
        }

        // Keep HushGram launcher shortcut pinned at rank 0
        val smClass = ShortcutManager::class.java
        hookSafe(
            "ShortcutManager.pushDynamicShortcut",
            declaredMethod(smClass, "pushDynamicShortcut", ShortcutInfo::class.java),
        ) { chain ->
            nonReentrant(GUARD_SHORTCUT, { chain.proceed() }) {
                val mgr = chain.thisObject as ShortcutManager
                val info = chain.getArg(0) as ShortcutInfo
                SettingsEntry.pushDynamicShortcut(mgr, info)
                null
            }
        }
        hookSafe(
            "ShortcutManager.addDynamicShortcuts",
            declaredMethod(smClass, "addDynamicShortcuts", List::class.java),
        ) { chain ->
            nonReentrant(GUARD_SHORTCUT, { chain.proceed() }) {
                @Suppress("UNCHECKED_CAST")
                SettingsEntry.addDynamicShortcuts(
                    chain.thisObject as ShortcutManager,
                    chain.getArg(0) as List<ShortcutInfo>,
                )
            }
        }
        hookSafe(
            "ShortcutManager.setDynamicShortcuts",
            declaredMethod(smClass, "setDynamicShortcuts", List::class.java),
        ) { chain ->
            nonReentrant(GUARD_SHORTCUT, { chain.proceed() }) {
                @Suppress("UNCHECKED_CAST")
                SettingsEntry.setDynamicShortcuts(
                    chain.thisObject as ShortcutManager,
                    chain.getArg(0) as List<ShortcutInfo>,
                )
            }
        }
        hookSafe(
            "ShortcutManager.updateShortcuts",
            declaredMethod(smClass, "updateShortcuts", List::class.java),
        ) { chain ->
            nonReentrant(GUARD_SHORTCUT, { chain.proceed() }) {
                @Suppress("UNCHECKED_CAST")
                SettingsEntry.updateShortcuts(
                    chain.thisObject as ShortcutManager,
                    chain.getArg(0) as List<ShortcutInfo>,
                )
            }
        }
        hookSafe(
            "ShortcutManager.removeAllDynamicShortcuts",
            declaredMethod(smClass, "removeAllDynamicShortcuts"),
        ) { chain ->
            nonReentrant(GUARD_SHORTCUT, { chain.proceed() }) {
                SettingsEntry.removeAllDynamicShortcuts(chain.thisObject as ShortcutManager)
                null
            }
        }

        // -----------------------------------------------------------------------------------------
        // 2. Open Links in External Browser
        // -----------------------------------------------------------------------------------------
        val browserActivity = loadClass("com.instagram.inappbrowser.fragments.BrowserLiteInMainProcessIGActivity")
        hookSafe(
            "BrowserLiteInMainProcessIGActivity.onCreate",
            declaredMethod(browserActivity, "onCreate", Bundle::class.java),
        ) { chain ->
            val res = chain.proceed()
            val act = chain.thisObject as? Activity
            if (act != null) {
                runCatching { ExternalBrowser.redirect(act, act.intent) }
            }
            res
        }
        hookSafe(
            "BrowserLiteInMainProcessIGActivity.onNewIntent",
            declaredMethod(browserActivity, "onNewIntent", Intent::class.java),
        ) { chain ->
            val act = chain.thisObject as? Activity
            val intent = chain.getArg(0) as? Intent
            if (act != null && intent != null) {
                val redirected = runCatching { ExternalBrowser.redirect(act, intent) }.getOrDefault(false)
                if (redirected) return@hookSafe null
            }
            chain.proceed()
        }

        // -----------------------------------------------------------------------------------------
        // 3. Allow Screenshots (FLAG_SECURE stripping)
        // -----------------------------------------------------------------------------------------
        hookSafe(
            "Window.setFlags",
            declaredMethod(Window::class.java, "setFlags", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
        ) { chain ->
            nonReentrant(GUARD_WINDOW_FLAGS, { chain.proceed() }) {
                ScreenshotBlock.setFlags(
                    chain.thisObject as Window,
                    chain.getArg(0) as Int,
                    chain.getArg(1) as Int,
                )
                null
            }
        }
        hookSafe(
            "Window.addFlags",
            declaredMethod(Window::class.java, "addFlags", Int::class.javaPrimitiveType!!),
        ) { chain ->
            nonReentrant(GUARD_WINDOW_FLAGS, { chain.proceed() }) {
                ScreenshotBlock.addFlags(chain.thisObject as Window, chain.getArg(0) as Int)
                null
            }
        }
        hookSafe(
            "SurfaceView.setSecure",
            declaredMethod(SurfaceView::class.java, "setSecure", Boolean::class.javaPrimitiveType!!),
        ) { chain ->
            val secure = chain.getArg(0) as Boolean
            if (secure && runCatching { ScreenshotBlock.lift() }.getOrDefault(false)) {
                chain.proceed(arrayOf(false))
            } else {
                chain.proceed()
            }
        }

        // -----------------------------------------------------------------------------------------
        // 4. Sanitize Sharing Links (Clipboard, Chooser, Direct Shares & Bio Shims)
        // -----------------------------------------------------------------------------------------
        hookSafe(
            "ClipboardManager.setPrimaryClip",
            declaredMethod(ClipboardManager::class.java, "setPrimaryClip", ClipData::class.java),
        ) { chain ->
            nonReentrant(GUARD_CLIPBOARD, { chain.proceed() }) {
                val clip = chain.getArg(0) as? ClipData
                if (clip == null) {
                    chain.proceed()
                } else {
                    LinkCleaner.setPrimaryClip(chain.thisObject as ClipboardManager, clip)
                    null
                }
            }
        }
        hookSafe(
            "Intent.createChooser(2)",
            declaredMethod(Intent::class.java, "createChooser", Intent::class.java, CharSequence::class.java),
        ) { chain ->
            nonReentrant(GUARD_CHOOSER, { chain.proceed() }) {
                LinkCleaner.createChooser(chain.getArg(0) as? Intent, chain.getArg(1) as? CharSequence)
            }
        }
        hookSafe(
            "Intent.createChooser(3)",
            declaredMethod(
                Intent::class.java,
                "createChooser",
                Intent::class.java,
                CharSequence::class.java,
                IntentSender::class.java,
            ),
        ) { chain ->
            nonReentrant(GUARD_CHOOSER, { chain.proceed() }) {
                LinkCleaner.createChooser(
                    chain.getArg(0) as? Intent,
                    chain.getArg(1) as? CharSequence,
                    chain.getArg(2) as? IntentSender,
                )
            }
        }
        hookSafe(
            "ContextWrapper.startActivity(1)",
            declaredMethod(ContextWrapper::class.java, "startActivity", Intent::class.java),
        ) { chain ->
            val intent = chain.getArg(0) as? Intent
            if (intent == null || !needsLinkClean(intent)) return@hookSafe chain.proceed()
            nonReentrant(GUARD_START_ACTIVITY, { chain.proceed() }) {
                LinkCleaner.startActivity(chain.thisObject as Context, intent)
                null
            }
        }
        hookSafe(
            "ContextWrapper.startActivity(2)",
            declaredMethod(ContextWrapper::class.java, "startActivity", Intent::class.java, Bundle::class.java),
        ) { chain ->
            val intent = chain.getArg(0) as? Intent
            if (intent == null || !needsLinkClean(intent)) return@hookSafe chain.proceed()
            nonReentrant(GUARD_START_ACTIVITY, { chain.proceed() }) {
                LinkCleaner.startActivity(chain.thisObject as Context, intent, chain.getArg(1) as? Bundle)
                null
            }
        }

        // -----------------------------------------------------------------------------------------
        // 5. Spoof Location
        // -----------------------------------------------------------------------------------------
        hookSafe("Location.getLatitude", declaredMethod(Location::class.java, "getLatitude")) { chain ->
            nonReentrant(GUARD_LOCATION, { chain.proceed() }) {
                SpoofLocation.latitude(chain.thisObject as Location)
            }
        }
        hookSafe("Location.getLongitude", declaredMethod(Location::class.java, "getLongitude")) { chain ->
            nonReentrant(GUARD_LOCATION, { chain.proceed() }) {
                SpoofLocation.longitude(chain.thisObject as Location)
            }
        }
        hookSafe(
            "Location.distanceTo",
            declaredMethod(Location::class.java, "distanceTo", Location::class.java),
        ) { chain ->
            nonReentrant(GUARD_LOCATION, { chain.proceed() }) {
                SpoofLocation.distanceTo(chain.thisObject as Location, chain.getArg(0) as Location)
            }
        }

        // -----------------------------------------------------------------------------------------
        // 6. Group Instagram's Notifications
        // -----------------------------------------------------------------------------------------
        val nmClass = NotificationManager::class.java
        hookSafe(
            "NotificationManager.notify(3)",
            declaredMethod(nmClass, "notify", String::class.java, Int::class.javaPrimitiveType!!, Notification::class.java),
        ) { chain ->
            nonReentrant(GUARD_NOTIFICATION, { chain.proceed() }) {
                val raw = chain.getArg(2) as Notification
                val notif = runCatching { MessagesLock.notification(raw) }.getOrDefault(raw)
                NotificationGroups.notify(
                    chain.thisObject as NotificationManager,
                    chain.getArg(0) as? String,
                    chain.getArg(1) as Int,
                    notif,
                )
                null
            }
        }
        hookSafe(
            "NotificationManager.notify(2)",
            declaredMethod(nmClass, "notify", Int::class.javaPrimitiveType!!, Notification::class.java),
        ) { chain ->
            nonReentrant(GUARD_NOTIFICATION, { chain.proceed() }) {
                val raw = chain.getArg(1) as Notification
                val notif = runCatching { MessagesLock.notification(raw) }.getOrDefault(raw)
                NotificationGroups.notify(
                    chain.thisObject as NotificationManager,
                    chain.getArg(0) as Int,
                    notif,
                )
                null
            }
        }
        hookSafe(
            "NotificationManager.cancel(2)",
            declaredMethod(nmClass, "cancel", String::class.java, Int::class.javaPrimitiveType!!),
        ) { chain ->
            nonReentrant(GUARD_NOTIFICATION, { chain.proceed() }) {
                NotificationGroups.cancel(
                    chain.thisObject as NotificationManager,
                    chain.getArg(0) as? String,
                    chain.getArg(1) as Int,
                )
                null
            }
        }
        hookSafe(
            "NotificationManager.cancel(1)",
            declaredMethod(nmClass, "cancel", Int::class.javaPrimitiveType!!),
        ) { chain ->
            nonReentrant(GUARD_NOTIFICATION, { chain.proceed() }) {
                NotificationGroups.cancel(chain.thisObject as NotificationManager, chain.getArg(0) as Int)
                null
            }
        }

        // -----------------------------------------------------------------------------------------
        // 7. Turn Off HDR Brightness Boosts
        // -----------------------------------------------------------------------------------------
        hookSafe(
            "Window.setColorMode",
            declaredMethod(Window::class.java, "setColorMode", Int::class.javaPrimitiveType!!),
        ) { chain ->
            nonReentrant(GUARD_HDR, { chain.proceed() }) {
                HdrBoost.colorMode(chain.thisObject as Window, chain.getArg(0) as Int)
                null
            }
        }
        if (Build.VERSION.SDK_INT >= 35) {
            hookSafe(
                "Window.setDesiredHdrHeadroom",
                declaredMethod(Window::class.java, "setDesiredHdrHeadroom", Float::class.javaPrimitiveType!!),
            ) { chain ->
                nonReentrant(GUARD_HDR, { chain.proceed() }) {
                    HdrBoost.windowHeadroom(chain.thisObject as Window, chain.getArg(0) as Float)
                    null
                }
            }
            hookSafe(
                "SurfaceView.setDesiredHdrHeadroom",
                declaredMethod(SurfaceView::class.java, "setDesiredHdrHeadroom", Float::class.javaPrimitiveType!!),
            ) { chain ->
                nonReentrant(GUARD_HDR, { chain.proceed() }) {
                    HdrBoost.surfaceViewHeadroom(chain.thisObject as SurfaceView, chain.getArg(0) as Float)
                    null
                }
            }
            hookSafe(
                "SurfaceControl.Transaction.setDesiredHdrHeadroom",
                declaredMethod(
                    SurfaceControl.Transaction::class.java,
                    "setDesiredHdrHeadroom",
                    SurfaceControl::class.java,
                    Float::class.javaPrimitiveType!!,
                ),
            ) { chain ->
                nonReentrant(GUARD_HDR, { chain.proceed() }) {
                    HdrBoost.transactionHeadroom(
                        chain.thisObject as SurfaceControl.Transaction,
                        chain.getArg(0) as SurfaceControl,
                        chain.getArg(1) as Float,
                    )
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 34) {
            hookSafe(
                "SurfaceControl.Transaction.setExtendedRangeBrightness",
                declaredMethod(
                    SurfaceControl.Transaction::class.java,
                    "setExtendedRangeBrightness",
                    SurfaceControl::class.java,
                    Float::class.javaPrimitiveType!!,
                    Float::class.javaPrimitiveType!!,
                ),
            ) { chain ->
                nonReentrant(GUARD_HDR, { chain.proceed() }) {
                    HdrBoost.extendedRangeBrightness(
                        chain.thisObject as SurfaceControl.Transaction,
                        chain.getArg(0) as SurfaceControl,
                        chain.getArg(1) as Float,
                        chain.getArg(2) as Float,
                    )
                }
            }
            hookSafe("Display.getHdrSdrRatio", declaredMethod(Display::class.java, "getHdrSdrRatio")) { chain ->
                nonReentrant(GUARD_HDR, { chain.proceed() }) {
                    HdrBoost.hdrSdrRatio(chain.thisObject as Display)
                }
            }
            hookSafe(
                "Display.Mode.getSupportedHdrTypes",
                declaredMethod(Display.Mode::class.java, "getSupportedHdrTypes"),
            ) { chain ->
                nonReentrant(GUARD_HDR, { chain.proceed() }) {
                    HdrBoost.modeHdrTypes(chain.thisObject as Display.Mode)
                }
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            hookSafe(
                "SurfaceControl.Transaction.setDataSpace",
                declaredMethod(
                    SurfaceControl.Transaction::class.java,
                    "setDataSpace",
                    SurfaceControl::class.java,
                    Int::class.javaPrimitiveType!!,
                ),
            ) { chain ->
                nonReentrant(GUARD_HDR, { chain.proceed() }) {
                    HdrBoost.dataSpace(
                        chain.thisObject as SurfaceControl.Transaction,
                        chain.getArg(0) as SurfaceControl,
                        chain.getArg(1) as Int,
                    )
                }
            }
        }
        hookSafe("Display.isHdr", declaredMethod(Display::class.java, "isHdr")) { chain ->
            nonReentrant(GUARD_HDR, { chain.proceed() }) {
                HdrBoost.isHdr(chain.thisObject as Display)
            }
        }
        hookSafe(
            "Display.HdrCapabilities.getSupportedHdrTypes",
            declaredMethod(Display.HdrCapabilities::class.java, "getSupportedHdrTypes"),
        ) { chain ->
            nonReentrant(GUARD_HDR, { chain.proceed() }) {
                HdrBoost.hdrTypes(chain.thisObject as Display.HdrCapabilities)
            }
        }

        // -----------------------------------------------------------------------------------------
        // 8. Remove Advertising ID (Manifest resource patch ported to Vector runtime hooks)
        // -----------------------------------------------------------------------------------------
        val adIdInfo = loadClass("com.google.android.gms.ads.identifier.AdvertisingIdClient\$Info")
        hookSafe("AdvertisingIdClient.Info.getId", declaredMethod(adIdInfo, "getId")) { chain ->
            if (configProvider().blockAdIdEnabled) "00000000-0000-0000-0000-000000000000" else chain.proceed()
        }
        hookSafe(
            "AdvertisingIdClient.Info.isLimitAdTrackingEnabled",
            declaredMethod(adIdInfo, "isLimitAdTrackingEnabled"),
        ) { chain ->
            if (configProvider().blockAdIdEnabled) true else chain.proceed()
        }
        val adServicesAdId = loadClass("android.adservices.adid.AdId")
        hookSafe("AdId.getAdId", declaredMethod(adServicesAdId, "getAdId")) { chain ->
            if (configProvider().blockAdIdEnabled) "00000000-0000-0000-0000-000000000000" else chain.proceed()
        }
        val contextImpl = loadClass("android.app.ContextImpl")
        hookSafe(
            "ContextImpl.checkPermission",
            declaredMethod(
                contextImpl,
                "checkPermission",
                String::class.java,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            ),
        ) { chain ->
            val perm = chain.getArg(0) as? String
            if (perm != null && perm in AD_PERMISSIONS && configProvider().blockAdIdEnabled) {
                PackageManager.PERMISSION_DENIED
            } else {
                chain.proceed()
            }
        }

        // -----------------------------------------------------------------------------------------
        // 9. Pure Black Dark Mode + Accent Color + Prism Sans Font (<clinit> + Resources runtime hooks)
        // -----------------------------------------------------------------------------------------
        for (paletteName in listOf(
            "com.instagram.compose.core.theme.BasePrismColors",
            "com.instagram.compose.core.theme.BasePrismColorsV2",
        )) {
            val paletteClass = loadClass(paletteName)
            hookClinitSafe("$paletteName.<clinit>", paletteClass) { chain ->
                val res = chain.proceed()
                if (paletteClass != null) {
                    runCatching { patchComposePalette(paletteClass, configProvider().pureBlackEnabled) }
                        .onFailure { xposed.log(Log.WARN, TAG, "Palette patch failed for $paletteName", it) }
                }
                res
            }
        }

        // Instagram 458 Prism Sans static Typeface holder (`X.01iQ.<clinit>`)
        val prismFontClass = loadClass("X.01iQ")
        hookClinitSafe("X.01iQ.<clinit>", prismFontClass) { chain ->
            val res = chain.proceed()
            if (prismFontClass != null) {
                runCatching { patchPrismTypefaces(prismFontClass) }
                    .onFailure { xposed.log(Log.WARN, TAG, "Prism font clinit patch failed", it) }
            }
            res
        }

        // Runtime color & ColorStateList interception (replaces styles.xml / AccentTheme XML overlays)
        val resClass = Resources::class.java
        hookSafe(
            "Resources.getColor(2)",
            declaredMethod(resClass, "getColor", Int::class.javaPrimitiveType!!, Resources.Theme::class.java),
        ) { chain ->
            val orig = chain.proceed() as Int
            nonReentrant(GUARD_RESOURCES, { orig }) {
                transformColor(orig, isDarkMode(chain.thisObject as? Resources), configProvider().pureBlackEnabled)
            }
        }
        hookSafe(
            "Resources.getColor(1)",
            declaredMethod(resClass, "getColor", Int::class.javaPrimitiveType!!),
        ) { chain ->
            val orig = chain.proceed() as Int
            nonReentrant(GUARD_RESOURCES, { orig }) {
                transformColor(orig, isDarkMode(chain.thisObject as? Resources), configProvider().pureBlackEnabled)
            }
        }
        hookSafe(
            "TypedArray.getColor",
            declaredMethod(TypedArray::class.java, "getColor", Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
        ) { chain ->
            val orig = chain.proceed() as Int
            nonReentrant(GUARD_RESOURCES, { orig }) {
                val ta = chain.thisObject as? TypedArray
                val dark = isDarkMode(runCatching { ta?.resources }.getOrNull())
                transformColor(orig, dark, configProvider().pureBlackEnabled)
            }
        }
        hookSafe(
            "Resources.getColorStateList(2)",
            declaredMethod(resClass, "getColorStateList", Int::class.javaPrimitiveType!!, Resources.Theme::class.java),
        ) { chain ->
            val orig = chain.proceed() as? ColorStateList ?: return@hookSafe null
            nonReentrant(GUARD_RESOURCES, { orig }) {
                AccentColor.list(orig)
            }
        }

        // -----------------------------------------------------------------------------------------
        // 10. Reel Download Row Injection (Instagram 458 new Reels 3-dot sheet bypasses X.0CHw.A07)
        // -----------------------------------------------------------------------------------------
        val reelMenuHelper = loadClass("X.08QB")
        val mediaOptionClass = loadClass("com.instagram.feed.media.mediaoption.MediaOption\$Option")
        val downloadOption = runCatching { mediaOptionClass?.getField("DOWNLOAD")?.get(null) }.getOrNull()
        if (reelMenuHelper != null && downloadOption != null) {
            val addRowMethod = reelMenuHelper.declaredMethods.firstOrNull {
                it.name == "A0c" && it.parameterCount == 4 && it.returnType == Void.TYPE
            }
            if (addRowMethod != null) {
                addRowMethod.isAccessible = true
                hookSafe("X.08QB.A0c(ReelDownload)", addRowMethod) { chain ->
                    val option = chain.getArg(1)
                    val sheet = chain.getArg(2)
                    if (option === downloadOption && sheet != null) {
                        reelSheetsWithDownload[sheet] = true
                        return@hookSafe chain.proceed()
                    }
                    val res = chain.proceed()
                    if (sheet != null && reelSheetsWithDownload[sheet] != true) {
                        val enabled = runCatching { ReelDownload.offer(false) }.getOrDefault(false)
                        if (enabled) {
                            nonReentrant(GUARD_REEL_ROW, { res }) {
                                reelSheetsWithDownload[sheet] = true
                                runCatching {
                                    addRowMethod.invoke(
                                        chain.thisObject,
                                        chain.getArg(0),
                                        downloadOption,
                                        sheet,
                                        chain.getArg(3),
                                    )
                                    xposed.log(Log.INFO, "HushGramVector", "Injected DOWNLOAD row into Reel 3-dot sheet")
                                }.onFailure { t ->
                                    xposed.log(Log.WARN, TAG, "Failed to inject DOWNLOAD row", t)
                                }
                                res
                            }
                        }
                    }
                    res
                }
            }
        }

        val clipsDownloadHelper = loadClass("X.0CHw")
        if (clipsDownloadHelper != null) {
            for (m in clipsDownloadHelper.declaredMethods) {
                if (m.name == "A07" && m.returnType == Boolean::class.javaPrimitiveType && m.parameterCount == 2) {
                    hookSafe("X.0CHw.A07", m) { chain ->
                        val orig = chain.proceed() as Boolean
                        runCatching { ReelDownload.offer(orig) }.getOrDefault(orig)
                    }
                } else if (m.name == "A0B" && m.returnType == Boolean::class.javaPrimitiveType && m.parameterCount == 2) {
                    hookSafe("X.0CHw.A0B", m) { chain ->
                        val orig = chain.proceed() as Boolean
                        runCatching { ReelDownload.withhold(orig) }.getOrDefault(orig)
                    }
                }
            }
        }

        return installed
    }

    private fun isDarkMode(resources: Resources?): Boolean {
        val cfg = resources?.configuration ?: return false
        return (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun transformColor(color: Int, darkMode: Boolean, pureBlackEnabled: Boolean): Int {
        var c = color
        if (darkMode && pureBlackEnabled) {
            if (c == PRISM_BLACK_INT || c == PRISM_SHEET_DARK_INT || c == PRISM_STORY_DARK_INT) {
                return PURE_BLACK_INT
            }
        }
        c = AccentColor.color(c)
        return c
    }

    private fun patchComposePalette(clazz: Class<*>, pureBlackEnabled: Boolean) {
        val accessFlagsField = runCatching {
            java.lang.reflect.Field::class.java.getDeclaredField("accessFlags").apply { isAccessible = true }
        }.getOrNull()

        fun clearFinalIfNeeded(field: java.lang.reflect.Field) {
            if (Modifier.isFinal(field.modifiers) && accessFlagsField != null) {
                runCatching {
                    val flags = accessFlagsField.getInt(field)
                    accessFlagsField.setInt(field, flags and Modifier.FINAL.inv())
                }
            }
        }

        for (field in clazz.declaredFields) {
            if (!Modifier.isStatic(field.modifiers)) continue
            if (field.type == Long::class.javaPrimitiveType) {
                field.isAccessible = true
                val orig = field.getLong(null)
                var updated = AccentColor.composeColor(orig)
                if (pureBlackEnabled) {
                    if (updated == PRISM_BLACK_COMPOSE_LONG) {
                        updated = PURE_BLACK_COMPOSE_LONG
                    } else if (updated == 0xFF0C1014L) {
                        updated = 0xFF000000L
                    }
                }
                if (updated != orig) {
                    clearFinalIfNeeded(field)
                    runCatching { field.setLong(null, updated) }
                }
            } else if (field.type == Int::class.javaPrimitiveType) {
                field.isAccessible = true
                val orig = field.getInt(null)
                var updated = AccentColor.color(orig)
                if (pureBlackEnabled && updated == PRISM_BLACK_INT) {
                    updated = PURE_BLACK_INT
                }
                if (updated != orig) {
                    clearFinalIfNeeded(field)
                    runCatching { field.setInt(null, updated) }
                }
            }
        }
    }

    private fun patchPrismTypefaces(clazz: Class<*>) {
        for (field in clazz.declaredFields) {
            if (!Modifier.isStatic(field.modifiers)) continue
            if (field.type != Typeface::class.java) continue
            field.isAccessible = true
            val orig = field.get(null) as? Typeface ?: continue
            val swapped = Fonts.prismTypeface(orig)
            if (swapped != null && swapped !== orig) {
                field.set(null, swapped)
            }
        }
    }

    private fun attachLogoLongPress(root: View) {
        val target = findLogoView(root) ?: root
        SettingsEntry.watchLogo(target)
    }

    private fun findLogoView(view: View): View? {
        val id = view.id
        if (id != View.NO_ID) {
            val name = runCatching { view.resources.getResourceEntryName(id) }.getOrNull()
            if (name != null && (name.contains("logo", ignoreCase = true) || name.contains("title_logo", ignoreCase = true))) {
                return view
            }
        }
        val desc = view.contentDescription?.toString()
        if (desc != null && desc.equals("Instagram", ignoreCase = true)) {
            return view
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                val found = findLogoView(view.getChildAt(i))
                if (found != null) return found
            }
        }
        return null
    }

    private fun needsLinkClean(intent: Intent): Boolean {
        if (Intent.ACTION_SEND == intent.action) return true
        val data = intent.data ?: return false
        val scheme = data.scheme?.lowercase(Locale.ROOT)
        if (scheme == "sms" || scheme == "smsto" || scheme == "mms" || scheme == "mmsto") return true
        val host = data.host?.lowercase(Locale.ROOT) ?: return false
        return host in SHIM_HOSTS
    }
}
