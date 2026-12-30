package com.halovoid.bunori.ui.core.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.halovoid.bunori.data.repository.StorageRepository
import com.halovoid.bunori.ui.core.theme.DarkSurface

private data class CoverPalette(
    val top: Color,
    val bottom: Color,
    val accent: Color
)

private data class CoverQuip(
    val face: String,
    val compactFace: String,
    val caption: String
)

private val CoverPalettes = listOf(
    CoverPalette(Color(0xFF1E293B), Color(0xFF0F172A), Color(0xFF94A3B8)), // Slate
    CoverPalette(Color(0xFF2E1065), Color(0xFF130B2E), Color(0xFFC4B5FD)), // Deep Purple
    CoverPalette(Color(0xFF14532D), Color(0xFF071F14), Color(0xFF86EFAC)), // Deep Emerald
    CoverPalette(Color(0xFF581C4F), Color(0xFF240B22), Color(0xFFF0ABFC)), // Deep Plum
    CoverPalette(Color(0xFF292524), Color(0xFF141210), Color(0xFFFCD34D)), // Charcoal / Amber
    CoverPalette(Color(0xFF0C4A6E), Color(0xFF062336), Color(0xFF7DD3FC)), // Deep Ocean
    CoverPalette(Color(0xFF6B1D3B), Color(0xFF2B0A18), Color(0xFFFDA4AF)), // Wine / Rose
    CoverPalette(Color(0xFF6C2D19), Color(0xFF2B1108), Color(0xFFFDBA74))  // Terracotta
)

private val CoverQuips = listOf(
    CoverQuip("(¬_¬)", "¬_¬", "COVER SOLD SEPARATELY"),
    CoverQuip("( ˙-˙ )", "˙_˙", "ARTIST ON HIATUS"),
    CoverQuip("( •_•)", "•_•", "TRUST ME, IT'S PEAK"),
    CoverQuip("(・_・;)", "o_o", "COVER.PNG MISSING"),
    CoverQuip("¯\\_(ツ)_/¯", "?_?", "IMAGINE COOL ART"),
    CoverQuip("( ˘︹˘ )", "u_u", "BUDGET: $0.00"),
    CoverQuip("(￣_￣)", "-_-", "NO COVER, JUST VIBES"),
    CoverQuip("(ó﹏ò｡)", "ò_ó", "SHY BOOK"),
    CoverQuip("( •́ .•̀)", "•_•", "PLOT > COVER"),
    CoverQuip("( •̀ᴗ•́ )", ">_>", "SOON™")
)

private fun positiveHash(key: String): Int = key.hashCode() and 0x7fffffff

private fun pickCoverPalette(title: String): CoverPalette =
    CoverPalettes[positiveHash(title) % CoverPalettes.size]

private fun pickCoverQuip(title: String): CoverQuip =
    CoverQuips[(positiveHash(title) ushr 4) % CoverQuips.size]

/**
 * Resilient Novel Cover Image component.
 * - Tries primary `coverUrl` (local/cached file or web URL).
 * - Falls back to `coverHttpsUrl` if `coverUrl` fails.
 * - Displays a stylized book cover fallback with dynamic gradient, book icon, and title if all images fail or are null.
 */
@Composable
fun NovelCoverImage(
    coverUrl: String?,
    coverHttpsUrl: String?,
    title: String,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    shape: Shape = RoundedCornerShape(8.dp),
    showTitleInFallback: Boolean = true
) {
    val context = LocalContext.current
    var currentModel by remember(coverUrl, coverHttpsUrl) {
        mutableStateOf<Any?>(coverUrl ?: coverHttpsUrl)
    }

    LaunchedEffect(coverUrl, coverHttpsUrl) {
        if (!coverUrl.isNullOrBlank()) {
            val storageRepo = StorageRepository.getInstance(context)
            val resolved = storageRepo.relativeToUri(coverUrl)
            currentModel = resolved ?: coverUrl
        } else {
            currentModel = coverHttpsUrl
        }
    }

    var isFailed by remember(currentModel) {
        mutableStateOf(currentModel == null)
    }

    Box(
        modifier = modifier
            .clip(shape)
            .background(DarkSurface),
        contentAlignment = Alignment.Center
    ) {
        if (!isFailed && currentModel != null) {
            AsyncImage(
                model = ImageRequest.Builder(context)
                    .data(currentModel)
                    .crossfade(true)
                    .build(),
                contentDescription = title,
                modifier = Modifier.fillMaxSize(),
                contentScale = contentScale,
                onError = {
                    if (currentModel != coverHttpsUrl && !coverHttpsUrl.isNullOrBlank()) {
                        currentModel = coverHttpsUrl
                    } else {
                        isFailed = true
                    }
                }
            )
        } else {
            // Stylized Fallback Book Cover
            NovelCoverFallback(
                title = title,
                showTitle = showTitleInFallback,
                modifier = Modifier.fillMaxSize()
            )
        }
    }
}

@Composable
fun NovelCoverFallback(
    title: String,
    modifier: Modifier = Modifier,
    showTitle: Boolean = true
) {
    val palette = remember(title) { pickCoverPalette(title) }
    val quip = remember(title) { pickCoverQuip(title) }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Brush.verticalGradient(listOf(palette.top, palette.bottom)))
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            // Subtle paperback spine crease on the left
            val spineWidth = (size.width * 0.085f).coerceAtLeast(3.dp.toPx())
            drawRect(
                color = Color.Black.copy(alpha = 0.28f),
                topLeft = Offset.Zero,
                size = Size(spineWidth, size.height)
            )
            drawLine(
                color = palette.accent.copy(alpha = 0.16f),
                start = Offset(spineWidth, 0f),
                end = Offset(spineWidth, size.height),
                strokeWidth = 1.dp.toPx()
            )

            // Minimal inner jacket border on full-size covers
            if (showTitle && size.width >= 64.dp.toPx()) {
                val inset = 7.dp.toPx()
                val frameLeft = spineWidth + inset
                val frameTop = inset
                val frameWidth = (size.width - frameLeft - inset).coerceAtLeast(0f)
                val frameHeight = (size.height - inset * 2).coerceAtLeast(0f)
                drawRect(
                    color = palette.accent.copy(alpha = 0.14f),
                    topLeft = Offset(frameLeft, frameTop),
                    size = Size(frameWidth, frameHeight),
                    style = Stroke(width = 0.8.dp.toPx())
                )
            }
        }

        if (showTitle) {
            // Positioned slightly above center to stay clear of the card's bottom title overlay
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = 16.dp, end = 12.dp, top = 16.dp, bottom = 36.dp),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = quip.face,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontFamily = FontFamily.Monospace,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium
                        ),
                        color = palette.accent.copy(alpha = 0.92f),
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        overflow = TextOverflow.Clip
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Box(
                        modifier = Modifier
                            .width(20.dp)
                            .height(1.dp)
                            .background(palette.accent.copy(alpha = 0.35f))
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = quip.caption,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 8.sp,
                            fontWeight = FontWeight.SemiBold,
                            letterSpacing = 0.8.sp,
                            lineHeight = 11.sp
                        ),
                        color = Color.White.copy(alpha = 0.62f),
                        textAlign = TextAlign.Center,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = 3.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = quip.compactFace,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 8.sp,
                        fontWeight = FontWeight.Medium
                    ),
                    color = palette.accent.copy(alpha = 0.85f),
                    maxLines = 1,
                    overflow = TextOverflow.Clip
                )
            }
        }
    }
}
