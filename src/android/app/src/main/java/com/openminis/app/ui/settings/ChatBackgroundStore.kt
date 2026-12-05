package com.openminis.app.ui.settings

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Wallpaper
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.exifinterface.media.ExifInterface
import coil.compose.AsyncImage
import coil.request.CachePolicy
import coil.request.ImageRequest
import com.openminis.app.R
import com.openminis.app.ui.components.MinisButton
import com.openminis.app.ui.components.MinisTonalButton
import com.openminis.app.ui.theme.ChatColors
import com.openminis.app.ui.theme.ExpressiveTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

const val KEY_CHAT_BG_VERSION = "chat_bg_version"
const val KEY_CHAT_BG_ALPHA = "chat_bg_alpha"
const val DEFAULT_CHAT_BG_ALPHA = 0.35f
private const val MIN_CHAT_BG_ALPHA = 0.05f
private const val MAX_CHAT_BG_ALPHA = 1.0f
private const val MAX_BG_DIMENSION_PX = 2048

@Immutable
data class ChatBackgroundState(
    val file: File?,
    val version: Long,
    val alpha: Float,
) {
    val hasImage: Boolean get() = file != null && version > 0L
}

object ChatBackgroundStore {

    fun backgroundFile(context: Context): File =
        File(context.applicationContext.filesDir, "chat_background.jpg")

    fun currentState(context: Context): ChatBackgroundState {
        val prefs = getAppearancePrefs(context)
        val version = prefs.getLong(KEY_CHAT_BG_VERSION, 0L)
        val alpha = prefs.getFloat(KEY_CHAT_BG_ALPHA, DEFAULT_CHAT_BG_ALPHA)
            .coerceIn(MIN_CHAT_BG_ALPHA, MAX_CHAT_BG_ALPHA)
        val file = backgroundFile(context).takeIf { version > 0L && it.exists() && it.length() > 0L }
        return ChatBackgroundState(
            file = file,
            version = if (file != null) version else 0L,
            alpha = alpha,
        )
    }

    fun setAlpha(context: Context, alpha: Float) {
        val clamped = alpha.coerceIn(MIN_CHAT_BG_ALPHA, MAX_CHAT_BG_ALPHA)
        getAppearancePrefs(context).edit().putFloat(KEY_CHAT_BG_ALPHA, clamped).apply()
    }

    fun clearBackground(context: Context) {
        runCatching { backgroundFile(context).delete() }
        getAppearancePrefs(context).edit().putLong(KEY_CHAT_BG_VERSION, 0L).apply()
    }

    /**
     * Imports a user-selected image URI into app-private storage, downscaling
     * to at most [MAX_BG_DIMENSION_PX] on the longest edge and applying EXIF
     * rotation so portrait wallpapers display upright without OOM risk.
     */
    suspend fun importBackground(context: Context, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val appCtx = context.applicationContext
        val resolver = appCtx.contentResolver
        runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return@withContext false

            var sample = 1
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            while (longest / sample > MAX_BG_DIMENSION_PX) {
                sample *= 2
            }

            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val raw = resolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return@withContext false

            val rotationDeg = resolver.openInputStream(uri)?.use { input ->
                runCatching {
                    when (ExifInterface(input).getAttributeInt(
                        ExifInterface.TAG_ORIENTATION,
                        ExifInterface.ORIENTATION_NORMAL,
                    )) {
                        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                        else -> 0f
                    }
                }.getOrDefault(0f)
            } ?: 0f

            val finalBitmap = if (rotationDeg != 0f) {
                val matrix = Matrix().apply { postRotate(rotationDeg) }
                val rotated = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, matrix, true)
                if (rotated !== raw) raw.recycle()
                rotated
            } else {
                raw
            }

            val dest = backgroundFile(appCtx)
            val tmp = File(dest.parentFile, "${dest.name}.tmp")
            try {
                FileOutputStream(tmp).use { out ->
                    finalBitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)
                }
                if (!tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                    tmp.delete()
                }
            } finally {
                finalBitmap.recycle()
            }

            val version = System.currentTimeMillis()
            getAppearancePrefs(appCtx).edit().putLong(KEY_CHAT_BG_VERSION, version).apply()
            true
        }.getOrDefault(false)
    }
}

@Composable
fun rememberChatBackgroundState(context: Context): ChatBackgroundState {
    val prefs = remember(context) { getAppearancePrefs(context) }
    var version by remember { mutableLongStateOf(prefs.getLong(KEY_CHAT_BG_VERSION, 0L)) }
    var alpha by remember {
        mutableFloatStateOf(
            prefs.getFloat(KEY_CHAT_BG_ALPHA, DEFAULT_CHAT_BG_ALPHA)
                .coerceIn(MIN_CHAT_BG_ALPHA, MAX_CHAT_BG_ALPHA),
        )
    }

    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { sp, key ->
            when (key) {
                KEY_CHAT_BG_VERSION -> version = sp.getLong(key, 0L)
                KEY_CHAT_BG_ALPHA -> alpha = sp.getFloat(key, DEFAULT_CHAT_BG_ALPHA)
                    .coerceIn(MIN_CHAT_BG_ALPHA, MAX_CHAT_BG_ALPHA)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    val file = remember(context, version) {
        ChatBackgroundStore.backgroundFile(context).takeIf { version > 0L && it.exists() && it.length() > 0L }
    }
    return ChatBackgroundState(
        file = file,
        version = if (file != null) version else 0L,
        alpha = alpha,
    )
}

@Composable
fun ChatBackgroundImageLayer(
    state: ChatBackgroundState,
    modifier: Modifier = Modifier,
) {
    val file = state.file ?: return
    val context = LocalContext.current
    val request = remember(context, file, state.version) {
        ImageRequest.Builder(context)
            .data(file)
            .memoryCacheKey("chat_bg_${state.version}")
            .diskCachePolicy(CachePolicy.DISABLED)
            .crossfade(true)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        alpha = state.alpha,
        modifier = modifier,
    )
}

/**
 * Live bottom sheet opened from the chat screen's overflow menu so the user can
 * import/replace/clear the chat wallpaper and drag the opacity slider while
 * watching the actual conversation behind the sheet update in real time.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatBackgroundSheet(
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val bgState = rememberChatBackgroundState(context)
    var importing by remember { mutableStateOf(false) }

    val picker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            importing = true
            scope.launch {
                ChatBackgroundStore.importBackground(context, uri)
                importing = false
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        shape = RoundedCornerShape(
            topStart = ExpressiveTokens.SheetTopRadius,
            topEnd = ExpressiveTokens.SheetTopRadius,
        ),
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        scrimColor = Color.Black.copy(alpha = 0.14f),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primaryContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Wallpaper,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.size(19.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.appearance_chat_background),
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
            }

            if (bgState.hasImage) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = stringResource(R.string.appearance_chat_bg_opacity),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Surface(
                            shape = CircleShape,
                            color = MaterialTheme.colorScheme.primaryContainer,
                        ) {
                            Text(
                                text = "${(bgState.alpha * 100f).roundToInt()}%",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp),
                            )
                        }
                    }
                    Slider(
                        value = bgState.alpha,
                        onValueChange = { ChatBackgroundStore.setAlpha(context, it) },
                        valueRange = MIN_CHAT_BG_ALPHA..MAX_CHAT_BG_ALPHA,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                MinisButton(
                    onClick = {
                        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    enabled = !importing,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Image,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        stringResource(
                            if (bgState.hasImage) R.string.appearance_chat_bg_change
                            else R.string.appearance_chat_bg_import,
                        ),
                    )
                }
                if (bgState.hasImage) {
                    MinisTonalButton(
                        onClick = { ChatBackgroundStore.clearBackground(context) },
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Delete,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            stringResource(R.string.appearance_chat_bg_clear),
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}
