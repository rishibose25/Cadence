package com.example.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.annotation.DrawableRes
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.graphics.drawable.toBitmap
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import com.example.ui.model.ArtworkResResolver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Collections
import kotlin.math.max
import kotlin.math.min

/**
 * Primary and secondary ambient tint colors derived from a track's artwork.
 * Guaranteed to remain muted enough for readable foreground text over Material 3 dark surfaces.
 */
data class ArtworkPaletteColors(
    val primaryTint: Color,
    val secondaryTint: Color,
)

/**
 * Bounded LRU cache so track switches back and forth never re-decode artwork bitmaps.
 */
private object ArtworkPaletteCache {
    private const val MAX_ENTRIES = 48
    private val map = Collections.synchronizedMap(
        object : LinkedHashMap<String, ArtworkPaletteColors>(MAX_ENTRIES, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ArtworkPaletteColors>?): Boolean =
                size > MAX_ENTRIES
        },
    )

    fun get(key: String): ArtworkPaletteColors? = map[key]
    fun put(key: String, value: ArtworkPaletteColors) {
        map[key] = value
    }
}

/**
 * Pure-Kotlin dominant and secondary accent extractor from ARGB pixel arrays.
 * Avoids external palette dependencies, runs cleanly on JVM unit tests, and ignores
 * transparent, near-black, and near-white pixels to produce vibrant yet balanced tints.
 */
fun extractArtworkPalette(
    pixels: IntArray,
    fallbackPrimary: Color,
    fallbackSecondary: Color = fallbackPrimary,
): ArtworkPaletteColors {
    if (pixels.isEmpty()) {
        return ArtworkPaletteColors(
            primaryTint = clampBackdropLuminance(fallbackPrimary),
            secondaryTint = clampBackdropLuminance(fallbackSecondary),
        )
    }

    // 18 hue buckets (20° each) weighted by saturation & mid-range brightness.
    val hueBins = 18
    val binWeights = DoubleArray(hueBins)
    val binR = DoubleArray(hueBins)
    val binG = DoubleArray(hueBins)
    val binB = DoubleArray(hueBins)

    var totalValidWeight = 0.0
    var fallbackR = 0.0
    var fallbackG = 0.0
    var fallbackB = 0.0
    var fallbackCount = 0

    for (argb in pixels) {
        val a = (argb ushr 24) and 0xFF
        if (a < 180) continue

        val r = ((argb ushr 16) and 0xFF) / 255.0
        val g = ((argb ushr 8) and 0xFF) / 255.0
        val b = (argb and 0xFF) / 255.0

        fallbackR += r
        fallbackG += g
        fallbackB += b
        fallbackCount++

        val maxC = max(r, max(g, b))
        val minC = min(r, min(g, b))
        val delta = maxC - minC

        // Skip near-black, near-white, and desaturated grays for primary vibrant selection.
        if (maxC < 0.14 || (minC > 0.88 && delta < 0.12)) continue
        val sat = if (maxC == 0.0) 0.0 else delta / maxC
        if (sat < 0.18) continue

        val hueDeg = when {
            delta == 0.0 -> 0.0
            maxC == r -> 60.0 * (((g - b) / delta) % 6.0)
            maxC == g -> 60.0 * (((b - r) / delta) + 2.0)
            else -> 60.0 * (((r - g) / delta) + 4.0)
        }.let { if (it < 0.0) it + 360.0 else it }

        val bin = ((hueDeg / 360.0) * hueBins).toInt().coerceIn(0, hueBins - 1)
        // Prefer rich mid-bright colors over neon extremes.
        val brightnessWeight = 1.0 - kotlin.math.abs(maxC - 0.62)
        val weight = (sat * 1.4 + 0.25) * brightnessWeight.coerceAtLeast(0.2)
        binWeights[bin] += weight
        binR[bin] += r * weight
        binG[bin] += g * weight
        binB[bin] += b * weight
        totalValidWeight += weight
    }

    if (totalValidWeight < 1.0) {
        if (fallbackCount == 0) {
            return ArtworkPaletteColors(
                primaryTint = clampBackdropLuminance(fallbackPrimary),
                secondaryTint = clampBackdropLuminance(fallbackSecondary),
            )
        }
        val avg = Color(
            red = (fallbackR / fallbackCount).toFloat().coerceIn(0f, 1f),
            green = (fallbackG / fallbackCount).toFloat().coerceIn(0f, 1f),
            blue = (fallbackB / fallbackCount).toFloat().coerceIn(0f, 1f),
        )
        val blended = lerp(fallbackPrimary, avg, 0.35f)
        return ArtworkPaletteColors(
            primaryTint = clampBackdropLuminance(blended),
            secondaryTint = clampBackdropLuminance(fallbackSecondary),
        )
    }

    var primaryBin = 0
    for (i in 1 until hueBins) {
        if (binWeights[i] > binWeights[primaryBin]) {
            primaryBin = i
        }
    }

    val primaryColor = Color(
        red = (binR[primaryBin] / binWeights[primaryBin]).toFloat().coerceIn(0f, 1f),
        green = (binG[primaryBin] / binWeights[primaryBin]).toFloat().coerceIn(0f, 1f),
        blue = (binB[primaryBin] / binWeights[primaryBin]).toFloat().coerceIn(0f, 1f),
    )

    // Pick a distinct secondary hue bin at least 2 buckets away (>= 40° separation) if present.
    var secondaryBin = -1
    var bestSecondaryWeight = binWeights[primaryBin] * 0.16
    for (i in 0 until hueBins) {
        val circularDist = min(kotlin.math.abs(i - primaryBin), hueBins - kotlin.math.abs(i - primaryBin))
        if (circularDist >= 2 && binWeights[i] > bestSecondaryWeight) {
            bestSecondaryWeight = binWeights[i]
            secondaryBin = i
        }
    }

    val secondaryColor = if (secondaryBin >= 0) {
        Color(
            red = (binR[secondaryBin] / binWeights[secondaryBin]).toFloat().coerceIn(0f, 1f),
            green = (binG[secondaryBin] / binWeights[secondaryBin]).toFloat().coerceIn(0f, 1f),
            blue = (binB[secondaryBin] / binWeights[secondaryBin]).toFloat().coerceIn(0f, 1f),
        )
    } else {
        lerp(primaryColor, fallbackSecondary, 0.45f)
    }

    return ArtworkPaletteColors(
        primaryTint = clampBackdropLuminance(primaryColor),
        secondaryTint = clampBackdropLuminance(secondaryColor),
    )
}

/**
 * Ensures extracted colors never become harsh/blinding behind white/light typography.
 */
fun clampBackdropLuminance(color: Color, maxLuminance: Float = 0.28f): Color {
    val lum = 0.2126f * color.red + 0.7152f * color.green + 0.0722f * color.blue
    if (lum <= maxLuminance || lum <= 0.001f) {
        return color.copy(alpha = 1f)
    }
    val scale = (maxLuminance / lum).coerceIn(0.15f, 1f)
    return Color(
        red = (color.red * scale).coerceIn(0f, 1f),
        green = (color.green * scale).coerceIn(0f, 1f),
        blue = (color.blue * scale).coerceIn(0f, 1f),
        alpha = 1f,
    )
}

@Composable
fun rememberArtworkPalette(
    @DrawableRes artworkRes: Int,
    artworkUrl: String?,
    fallbackColor: Color,
    reducedMotion: Boolean,
): ArtworkPaletteColors {
    val context = LocalContext.current
    val surfaceAnchor = MaterialTheme.colorScheme.surface
    val safeRes = ArtworkResResolver.sanitizeArtworkRes(artworkRes)
    val cacheKey = remember(safeRes, artworkUrl, fallbackColor.toArgb()) {
        if (!artworkUrl.isNullOrBlank()) "url:$artworkUrl" else "res:$safeRes:${fallbackColor.toArgb()}"
    }

    val fallbackPalette = remember(fallbackColor, surfaceAnchor) {
        ArtworkPaletteColors(
            primaryTint = clampBackdropLuminance(lerp(surfaceAnchor, fallbackColor, 0.55f)),
            secondaryTint = clampBackdropLuminance(lerp(surfaceAnchor, fallbackColor, 0.32f)),
        )
    }

    var targetPalette by remember(cacheKey) {
        mutableStateOf(ArtworkPaletteCache.get(cacheKey) ?: fallbackPalette)
    }

    LaunchedEffect(cacheKey) {
        val cached = ArtworkPaletteCache.get(cacheKey)
        if (cached != null) {
            targetPalette = cached
            return@LaunchedEffect
        }

        val extracted = withContext(Dispatchers.Default) {
            val bitmap: Bitmap? = runCatching {
                if (!artworkUrl.isNullOrBlank()) {
                    val request = ImageRequest.Builder(context)
                        .data(artworkUrl)
                        .size(64, 64)
                        .allowHardware(false)
                        .build()
                    val result = context.imageLoader.execute(request)
                    (result as? SuccessResult)?.drawable?.toBitmap(
                        width = 64,
                        height = 64,
                        config = Bitmap.Config.ARGB_8888,
                    )
                } else {
                    val opts = BitmapFactory.Options().apply {
                        inSampleSize = 8
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    BitmapFactory.decodeResource(context.resources, safeRes, opts)
                }
            }.getOrNull()

            if (bitmap == null) {
                fallbackPalette
            } else {
                try {
                    val scaled = if (bitmap.width > 48 || bitmap.height > 48) {
                        Bitmap.createScaledBitmap(bitmap, 48, 48, true)
                    } else {
                        bitmap
                    }
                    val pixels = IntArray(scaled.width * scaled.height)
                    scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
                    if (scaled !== bitmap) scaled.recycle()
                    extractArtworkPalette(
                        pixels = pixels,
                        fallbackPrimary = fallbackPalette.primaryTint,
                        fallbackSecondary = fallbackPalette.secondaryTint,
                    )
                } catch (_: Throwable) {
                    fallbackPalette
                } finally {
                    runCatching { bitmap.recycle() }
                }
            }
        }
        ArtworkPaletteCache.put(cacheKey, extracted)
        targetPalette = extracted
    }

    val animMs = if (reducedMotion) 0 else 420
    val animatedPrimary by animateColorAsState(
        targetValue = targetPalette.primaryTint,
        animationSpec = tween(durationMillis = animMs, easing = FastOutSlowInEasing),
        label = "artwork_backdrop_primary",
    )
    val animatedSecondary by animateColorAsState(
        targetValue = targetPalette.secondaryTint,
        animationSpec = tween(durationMillis = animMs, easing = FastOutSlowInEasing),
        label = "artwork_backdrop_secondary",
    )

    return ArtworkPaletteColors(
        primaryTint = animatedPrimary,
        secondaryTint = animatedSecondary,
    )
}

/**
 * Full-bleed atmospheric gradient backdrop layered behind the Full Player and Synced Lyrics stage.
 * Uses subtle dual radial glows blended onto Material 3 `surface` so text remains effortlessly legible.
 */
@Composable
fun DynamicArtworkBackdrop(
    palette: ArtworkPaletteColors,
    modifier: Modifier = Modifier,
) {
    val baseSurface = MaterialTheme.colorScheme.surface
    val topColor = lerp(baseSurface, palette.primaryTint, 0.72f)
    val midColor = lerp(baseSurface, palette.secondaryTint, 0.36f)
    val primaryGlow = palette.primaryTint.copy(alpha = 0.42f)
    val secondaryGlow = palette.secondaryTint.copy(alpha = 0.30f)

    Canvas(modifier = modifier.fillMaxSize()) {
        drawRect(
            brush = Brush.verticalGradient(
                colorStops = arrayOf(
                    0.0f to topColor,
                    0.52f to midColor,
                    1.0f to baseSurface,
                ),
            ),
        )
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(primaryGlow, Color.Transparent),
                center = Offset(x = size.width * 0.22f, y = size.height * 0.16f),
                radius = size.maxDimension * 0.68f,
            ),
        )
        drawRect(
            brush = Brush.radialGradient(
                colors = listOf(secondaryGlow, Color.Transparent),
                center = Offset(x = size.width * 0.85f, y = size.height * 0.62f),
                radius = size.maxDimension * 0.62f,
            ),
        )
    }
}
