package io.github.kjh8078.voiceoverlay

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/**
 * Target AI/note application entry shown in settings and the radial fan overlay.
 *
 * Brand logo images are intentionally NOT bundled or cloned. On a real device,
 * [TargetAppRepository.loadAppIconOrNull] can display the installed app's launcher drawable
 * via [PackageManager] — this designated-icon path is the primary display in both the
 * settings list and the fan-out, with no bundled third-party icon assets (copyright/trademark).
 * Only when unresolved/uninstalled does the UI fall back to a colored circle with [initials].
 *
 * Apps whose package name is not publicly verified (Muse, 피클, Claude Duet) MUST keep
 * [packageName] as `null` until resolved by installed-app label matching or linked by the user.
 */
data class TargetApp(
    val id: String,
    val displayName: String,
    val packageName: String?,
    val accentColorHex: String,
    val initials: String
)

data class InstalledLauncherApp(
    val label: String,
    val packageName: String
)

data class ResolvedTargetApp(
    val app: TargetApp,
    val resolvedPackageName: String?,
    val isInstalled: Boolean,
    val resolvedByLabel: Boolean
)

/**
 * Pure list-management rules for the selected target app list (max 7 items, order preserved).
 * Kept Android-free so the rules can be independently verified.
 */
object TargetAppListRules {
    const val MAX_SELECTED_APPS = 7

    fun canAdd(current: List<TargetApp>, candidate: TargetApp): Boolean {
        if (current.size >= MAX_SELECTED_APPS) return false
        if (current.any { it.id == candidate.id }) return false
        if (!candidate.packageName.isNullOrBlank() &&
            current.any { it.packageName == candidate.packageName }
        ) {
            return false
        }
        return true
    }

    fun addApp(current: List<TargetApp>, candidate: TargetApp): List<TargetApp> {
        if (!canAdd(current, candidate)) return current
        return current + candidate
    }

    fun removeAt(current: List<TargetApp>, index: Int): List<TargetApp> {
        if (index !in current.indices) return current
        return current.filterIndexed { i, _ -> i != index }
    }

    fun moveUp(current: List<TargetApp>, index: Int): List<TargetApp> {
        if (index <= 0 || index !in current.indices) return current
        val mutable = current.toMutableList()
        val item = mutable.removeAt(index)
        mutable.add(index - 1, item)
        return mutable
    }

    fun moveDown(current: List<TargetApp>, index: Int): List<TargetApp> {
        if (index < 0 || index >= current.lastIndex) return current
        val mutable = current.toMutableList()
        val item = mutable.removeAt(index)
        mutable.add(index + 1, item)
        return mutable
    }

    fun linkPackage(
        current: List<TargetApp>,
        appId: String,
        packageName: String?
    ): List<TargetApp> {
        val cleaned = packageName?.trim()?.takeIf { it.isNotEmpty() }
        return current.map { item ->
            if (item.id == appId) item.copy(packageName = cleaned) else item
        }
    }

    fun enforceLimit(apps: List<TargetApp>): List<TargetApp> {
        val seenIds = HashSet<String>()
        val result = ArrayList<TargetApp>(MAX_SELECTED_APPS)
        for (app in apps) {
            if (result.size >= MAX_SELECTED_APPS) break
            if (seenIds.add(app.id)) {
                result.add(app)
            }
        }
        return result
    }

    /**
     * Combines optional clipboard text with the newly recognized voice transcript.
     *
     * Note: On Android 10 (API 29)+, background services without input focus cannot read
     * the system clipboard, so [clipboardText] may be null/blank even when [includeClipboard]
     * is true. In that case this safely returns [transcript] alone.
     */
    fun combineTranscriptWithClipboard(
        transcript: String,
        clipboardText: String?,
        includeClipboard: Boolean
    ): String {
        val cleanTranscript = transcript.trim()
        if (!includeClipboard) return cleanTranscript
        val cleanClipboard = clipboardText?.trim().orEmpty()
        if (cleanClipboard.isEmpty() || cleanClipboard == cleanTranscript) {
            return cleanTranscript
        }
        return "$cleanClipboard\n\n$cleanTranscript"
    }

    fun buildInitials(displayName: String): String {
        val trimmed = displayName.trim()
        if (trimmed.isEmpty()) return "AI"
        val words = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size >= 2) {
            val first = words[0].first()
            val second = words[1].first()
            return "$first$second".uppercase()
        }
        val firstChar = trimmed.first()
        // Korean / CJK single-word labels look cleanest with 1-2 characters.
        return if (firstChar.code in 0xAC00..0xD7A3) {
            trimmed.take(2)
        } else {
            trimmed.take(2).replaceFirstChar { it.uppercaseChar() }
        }
    }
}

/**
 * Built-in catalog of default and addable target apps.
 *
 * Known packages are populated only where verified; Muse, 피클, and Claude Duet intentionally
 * keep `packageName = null` so no unverified package ID is fabricated.
 */
object TargetAppCatalog {
    val defaultSelectedApps: List<TargetApp> = listOf(
        TargetApp(
            id = "muse",
            displayName = "Muse",
            packageName = null,
            accentColorHex = "#6D28D9",
            initials = "M"
        ),
        TargetApp(
            id = "claude",
            displayName = "Claude",
            packageName = "com.anthropic.claude",
            accentColorHex = "#C26D3A",
            initials = "Cl"
        ),
        TargetApp(
            id = "pickle",
            displayName = "피클",
            packageName = null,
            accentColorHex = "#2E7D32",
            initials = "피"
        ),
        TargetApp(
            id = "claude_duet",
            displayName = "Claude Duet",
            packageName = null,
            accentColorHex = "#9A4D2A",
            initials = "CD"
        ),
        TargetApp(
            id = "gemini",
            displayName = "Gemini",
            packageName = "com.google.android.apps.bard",
            accentColorHex = "#1A73E8",
            initials = "Ge"
        ),
        TargetApp(
            id = "samsung_notes",
            displayName = "삼성 노트",
            packageName = "com.samsung.android.app.notes",
            accentColorHex = "#D97706",
            initials = "노트"
        )
    )

    val additionalCatalogApps: List<TargetApp> = listOf(
        TargetApp(
            id = "band",
            displayName = "BAND",
            packageName = "com.nhn.android.band",
            accentColorHex = "#0F8A3B",
            initials = "BA"
        ),
        TargetApp(
            id = "chrome",
            displayName = "Chrome",
            packageName = "com.android.chrome",
            accentColorHex = "#2563EB",
            initials = "Ch"
        ),
        TargetApp(
            id = "drive",
            displayName = "Drive",
            packageName = "com.google.android.apps.docs",
            accentColorHex = "#0F9D58",
            initials = "Dr"
        ),
        TargetApp(
            id = "github",
            displayName = "GitHub",
            packageName = "com.github.android",
            accentColorHex = "#24292F",
            initials = "GH"
        ),
        TargetApp(
            id = "gmail",
            displayName = "Gmail",
            packageName = "com.google.android.gm",
            accentColorHex = "#C5221F",
            initials = "Gm"
        ),
        TargetApp(
            id = "google",
            displayName = "Google",
            packageName = "com.google.android.googlequicksearchbox",
            accentColorHex = "#1D4ED8",
            initials = "Go"
        )
    )

    val allCatalogApps: List<TargetApp> = defaultSelectedApps + additionalCatalogApps

    private val customColorPalette = listOf(
        "#0F766E",
        "#4338CA",
        "#B45309",
        "#BE185D",
        "#0369A1",
        "#3F6212"
    )

    fun colorForPackage(packageName: String): String {
        val index = (packageName.hashCode() and 0x7FFFFFFF) % customColorPalette.size
        return customColorPalette[index]
    }
}


/**
 * Single icon-rendering path used EVERYWHERE an installed app icon is shown:
 * settings selected list, addable catalog, installed-app picker dialog, and
 * the fan overlay. Before v9 each surface rendered differently (picker had
 * no icons at all, settings used FIT_CENTER at 38/34dp with no mask, fan used
 * CENTER_CROP in a white circle), so the same app looked different per screen.
 *
 * Launcher-identical treatment:
 * - Adaptive icons: the 108dp layer canvas is scaled so the 72dp visible
 *   viewport fills the icon bounds (x1.5, centered), exactly like a launcher.
 *   Drawing the raw drawable would show the full 108dp canvas, making the
 *   glyph look ~33% smaller than on the home screen.
 * - One mask everywhere: rounded rect, corner radius 22% of size
 *   (squircle-like, matching Samsung launcher shape closely).
 * - Legacy (non-adaptive) icons are fit-centered into the same bounds/mask.
 * - Rendered once per (package, sizePx) and cached; picker scrolling reuses.
 */
object AppIconRenderer {
    /** Icon size in settings lists and the installed-app picker. */
    const val LIST_ICON_DP = 40
    const val CORNER_RADIUS_RATIO = 0.22f

    private val cache = HashMap<String, Bitmap>()

    fun loadIconBitmapOrNull(
        packageManager: PackageManager,
        packageName: String?,
        sizePx: Int
    ): Bitmap? {
        if (packageName.isNullOrBlank() || sizePx <= 0) return null
        val key = "$packageName@$sizePx"
        cache[key]?.let { return it }
        val drawable = TargetAppRepository.loadAppIconOrNull(packageManager, packageName)
            ?: return null
        val bitmap = render(drawable, sizePx)
        if (cache.size > 240) cache.clear()
        cache[key] = bitmap
        return bitmap
    }

    fun render(drawable: Drawable, sizePx: Int): Bitmap {
        val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val radius = sizePx * CORNER_RADIUS_RATIO
        val mask = Path().apply {
            addRoundRect(
                RectF(0f, 0f, sizePx.toFloat(), sizePx.toFloat()),
                radius, radius, Path.Direction.CW
            )
        }
        canvas.clipPath(mask)
        if (drawable is AdaptiveIconDrawable) {
            // 108dp canvas -> 72dp viewport fills bounds: layer is 1.5x, offset -0.25x.
            val layerSize = (sizePx * 108f / 72f).toInt()
            val offset = (sizePx - layerSize) / 2
            val layerBounds = Rect(offset, offset, offset + layerSize, offset + layerSize)
            drawable.background?.let { it.bounds = layerBounds; it.draw(canvas) }
            drawable.foreground?.let { it.bounds = layerBounds; it.draw(canvas) }
        } else {
            val iw = drawable.intrinsicWidth
            val ih = drawable.intrinsicHeight
            if (iw > 0 && ih > 0 && iw != ih) {
                val scale = minOf(sizePx.toFloat() / iw, sizePx.toFloat() / ih)
                val w = (iw * scale).toInt(); val h = (ih * scale).toInt()
                val left = (sizePx - w) / 2; val top = (sizePx - h) / 2
                drawable.bounds = Rect(left, top, left + w, top + h)
            } else {
                drawable.bounds = Rect(0, 0, sizePx, sizePx)
            }
            drawable.draw(canvas)
        }
        return bitmap
    }
}

/**
 * Persistence (SharedPreferences + org.json JSONArray) and PackageManager resolution helpers.
 */
object TargetAppRepository {

    fun loadSelectedApps(context: Context): List<TargetApp> {
        val prefs = context.getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(VoiceOverlayPrefs.KEY_SELECTED_APPS_JSON, null)
        if (raw.isNullOrBlank()) {
            return TargetAppCatalog.defaultSelectedApps
        }
        return try {
            val array = JSONArray(raw)
            val parsed = ArrayList<TargetApp>(array.length())
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                val id = obj.optString("id", "").trim()
                val displayName = obj.optString("displayName", "").trim()
                if (id.isEmpty() || displayName.isEmpty()) continue
                val pkg = if (obj.isNull("packageName")) {
                    null
                } else {
                    obj.optString("packageName", "").trim().takeIf { it.isNotEmpty() }
                }
                val color = obj.optString("accentColorHex", "#0F766E").trim()
                    .ifEmpty { "#0F766E" }
                val initials = obj.optString("initials", "").trim()
                    .ifEmpty { TargetAppListRules.buildInitials(displayName) }
                parsed.add(
                    TargetApp(
                        id = id,
                        displayName = displayName,
                        packageName = pkg,
                        accentColorHex = color,
                        initials = initials
                    )
                )
            }
            TargetAppListRules.enforceLimit(parsed)
        } catch (_: Exception) {
            TargetAppCatalog.defaultSelectedApps
        }
    }

    fun saveSelectedApps(context: Context, apps: List<TargetApp>) {
        val limited = TargetAppListRules.enforceLimit(apps)
        val array = JSONArray()
        for (app in limited) {
            val obj = JSONObject().apply {
                put("id", app.id)
                put("displayName", app.displayName)
                if (app.packageName != null) {
                    put("packageName", app.packageName)
                } else {
                    put("packageName", JSONObject.NULL)
                }
                put("accentColorHex", app.accentColorHex)
                put("initials", app.initials)
            }
            array.put(obj)
        }
        val prefs = context.getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putString(VoiceOverlayPrefs.KEY_SELECTED_APPS_JSON, array.toString())
            .apply()
    }

    fun loadIncludeClipboard(context: Context): Boolean {
        val prefs = context.getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(VoiceOverlayPrefs.KEY_INCLUDE_CLIPBOARD, false)
    }

    fun saveIncludeClipboard(context: Context, enabled: Boolean) {
        val prefs = context.getSharedPreferences(VoiceOverlayPrefs.PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit()
            .putBoolean(VoiceOverlayPrefs.KEY_INCLUDE_CLIPBOARD, enabled)
            .apply()
    }

    fun getAddableCatalogApps(selected: List<TargetApp>): List<TargetApp> {
        val selectedIds = selected.map { it.id }.toSet()
        val selectedPkgs = selected.mapNotNull { it.packageName }.toSet()
        return TargetAppCatalog.allCatalogApps.filter { candidate ->
            candidate.id !in selectedIds &&
                (candidate.packageName == null || candidate.packageName !in selectedPkgs)
        }
    }

    fun fromInstalledApp(installed: InstalledLauncherApp): TargetApp {
        return TargetApp(
            id = "custom_${installed.packageName}",
            displayName = installed.label,
            packageName = installed.packageName,
            accentColorHex = TargetAppCatalog.colorForPackage(installed.packageName),
            initials = TargetAppListRules.buildInitials(installed.label)
        )
    }

    /**
     * Queries installed launchable apps (`ACTION_MAIN` + `CATEGORY_LAUNCHER`).
     * Requires matching `<queries>` entry in AndroidManifest.xml on Android 11+.
     */
    fun queryInstalledLauncherApps(packageManager: PackageManager): List<InstalledLauncherApp> {
        val mainIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }
        val resolveInfos = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.queryIntentActivities(
                    mainIntent,
                    PackageManager.ResolveInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.queryIntentActivities(mainIntent, 0)
            }
        } catch (_: Exception) {
            emptyList()
        }

        val byPackage = LinkedHashMap<String, InstalledLauncherApp>()
        for (info in resolveInfos) {
            val pkg = info.activityInfo?.packageName ?: continue
            if (byPackage.containsKey(pkg)) continue
            val label = info.loadLabel(packageManager)?.toString()?.trim().orEmpty()
                .ifEmpty { pkg }
            byPackage[pkg] = InstalledLauncherApp(label = label, packageName = pkg)
        }
        return byPackage.values.sortedBy { it.label.lowercase() }
    }

    /**
     * Attempts to resolve an unlinked app (where `packageName == null`) by matching
     * its display name against installed launcher app labels.
     */
    fun resolveByLabel(
        displayName: String,
        installedApps: List<InstalledLauncherApp>
    ): String? {
        val targetNorm = normalizeLabel(displayName)
        if (targetNorm.isEmpty()) return null

        installedApps.firstOrNull { normalizeLabel(it.label) == targetNorm }
            ?.let { return it.packageName }

        // Secondary exact match ignoring internal spaces (e.g., "Claude Duet" vs "ClaudeDuet").
        val compactTarget = targetNorm.replace(" ", "")
        installedApps.firstOrNull { normalizeLabel(it.label).replace(" ", "") == compactTarget }
            ?.let { return it.packageName }

        return null
    }

    fun resolveEffectiveTarget(
        packageManager: PackageManager,
        app: TargetApp,
        cachedInstalledApps: List<InstalledLauncherApp>? = null
    ): ResolvedTargetApp {
        val directPkg = app.packageName?.trim()?.takeIf { it.isNotEmpty() }
        if (directPkg != null) {
            val installed = isPackageInstalled(packageManager, directPkg)
            return ResolvedTargetApp(
                app = app,
                resolvedPackageName = directPkg,
                isInstalled = installed,
                resolvedByLabel = false
            )
        }

        val installedList = cachedInstalledApps ?: queryInstalledLauncherApps(packageManager)
        val matchedPkg = resolveByLabel(app.displayName, installedList)
        return ResolvedTargetApp(
            app = app,
            resolvedPackageName = matchedPkg,
            isInstalled = matchedPkg != null,
            resolvedByLabel = matchedPkg != null
        )
    }

    fun isPackageInstalled(packageManager: PackageManager, packageName: String): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0L))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (_: Exception) {
            false
        }
    }

    fun loadAppIconOrNull(packageManager: PackageManager, packageName: String?): Drawable? {
        if (packageName.isNullOrBlank()) return null
        return try {
            packageManager.getApplicationIcon(packageName)
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun normalizeLabel(label: String): String {
        return label.trim().lowercase().replace(Regex("\\s+"), " ")
    }
}
