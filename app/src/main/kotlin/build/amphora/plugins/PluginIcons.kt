package build.amphora.plugins

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import build.amphora.ui.components.SourceMark
import build.amphora.ui.theme.Amphora
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Plugin APK launcher icons, rendered once per package install (keyed by `lastUpdateTime`) and kept
 * in memory for the process. Plugin packages are visible to the host through the plugin-host
 * manifest's `GAME_SOURCE_PLUGIN` `<queries>` intent, so no extra visibility is needed.
 */
internal object PluginIcons {
    private class Entry(val updatedAt: Long, val icon: ImageBitmap?)

    private val cache = ConcurrentHashMap<String, Entry>()

    /** The last rendered icon, synchronously: no placeholder flash when a screen comes back. */
    fun peek(packageName: String): ImageBitmap? = cache[packageName]?.icon

    /**
     * The package's own icon, or null when it ships none (no `android:icon`, or the platform's
     * stock `sym_def_app_icon` robot), so callers fall back to a monogram.
     */
    suspend fun load(context: Context, packageName: String): ImageBitmap? = withContext(Dispatchers.IO) {
        if (packageName.startsWith("wasm:")) return@withContext null
        val pm = context.packageManager
        val info = try {
            pm.getPackageInfo(packageName, 0)
        } catch (_: PackageManager.NameNotFoundException) {
            cache.remove(packageName)
            return@withContext null
        }
        cache[packageName]?.takeIf { it.updatedAt == info.lastUpdateTime }?.let { return@withContext it.icon }
        val icon = info.applicationInfo?.let { runCatching { render(pm, it) }.getOrNull() }
        cache[packageName] = Entry(info.lastUpdateTime, icon)
        icon
    }

    private fun render(pm: PackageManager, app: ApplicationInfo): ImageBitmap? {
        if (app.icon == 0 || app.icon == android.R.drawable.sym_def_app_icon) return null
        val drawable = app.loadUnbadgedIcon(pm)
        if (drawable.isStock(pm)) return null
        val bitmap = createBitmap(ICON_PX, ICON_PX)
        val canvas = Canvas(bitmap)
        if (drawable is AdaptiveIconDrawable) {
            // Unmasked: the tile clips to its own shape. Each 108dp layer shows its middle 72dp,
            // so the layers overhang the bitmap by a quarter of its side on every edge.
            val overhang = ICON_PX / 4
            listOfNotNull(drawable.background, drawable.foreground).forEach {
                it.setBounds(-overhang, -overhang, ICON_PX + overhang, ICON_PX + overhang)
                it.draw(canvas)
            }
        } else {
            drawable.setBounds(0, 0, ICON_PX, ICON_PX)
            drawable.draw(canvas)
        }
        return bitmap.asImageBitmap()
    }

    private fun Drawable.isStock(pm: PackageManager): Boolean {
        val stock = pm.defaultActivityIcon.constantState
        return stock != null && constantState == stock
    }

    /** Big enough for the 56dp store tile on a ~3x screen; smaller tiles downsample it. */
    private const val ICON_PX = 192
}

/**
 * [packageName]'s launcher icon, or null while loading or when it has none. Re-checked each time
 * the screen starts, so a plugin updated in the background shows its new icon on return.
 */
@Composable
internal fun rememberPluginIcon(packageName: String?): ImageBitmap? {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val icon by produceState(packageName?.let(PluginIcons::peek), packageName, lifecycle) {
        if (packageName == null) {
            value = null
            return@produceState
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            value = PluginIcons.load(context, packageName)
        }
    }
    return icon
}

/** A plugin's [SourceMark]: its APK icon when it ships one, else [title]'s monogram in [tint]. */
@Composable
internal fun PluginMark(
    packageName: String?,
    title: String,
    modifier: Modifier = Modifier,
    size: Dp = 36.dp,
    tint: Color = Amphora.colors.accent,
    enabled: Boolean = true,
    shape: Shape = MaterialTheme.shapes.small,
) {
    SourceMark(
        title = title,
        icon = rememberPluginIcon(packageName),
        modifier = modifier,
        size = size,
        tint = tint,
        enabled = enabled,
        shape = shape,
    )
}
