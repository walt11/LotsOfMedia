package net.jwalter.lotsofmedia.ui

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import coil.imageLoader
import coil.request.ImageRequest
import coil.request.SuccessResult
import android.graphics.drawable.BitmapDrawable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** A dark, saturated version of an artwork's color, used to tint a whole page. */
@Composable
fun rememberArtworkTint(url: String?, music: Boolean = false): Color {
    val context = LocalContext.current
    var tint by remember(url) { mutableStateOf(Cinema.background) }
    LaunchedEffect(url) {
        if (url == null) return@LaunchedEffect
        val result = context.imageLoader.execute(ImageRequest.Builder(context).data(url).allowHardware(false).size(60, 90).build())
        val bitmap = ((result as? SuccessResult)?.drawable as? BitmapDrawable)?.bitmap ?: return@LaunchedEffect
        val avg = withContext(Dispatchers.Default) { averageColor(bitmap) } ?: return@LaunchedEffect
        val hsv = FloatArray(3)
        android.graphics.Color.colorToHSV(avg, hsv)
        hsv[1] = (hsv[1] * 1.25f).coerceIn(0.35f, 0.85f)
        hsv[2] = if (music) 0.42f else 0.24f
        tint = Color(android.graphics.Color.HSVToColor(hsv))
    }
    return tint
}

private fun averageColor(bitmap: Bitmap): Int? {
    var r = 0L; var g = 0L; var b = 0L; var n = 0L
    val step = maxOf(1, bitmap.width * bitmap.height / 2000)
    var i = 0
    for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
        if (i++ % step != 0) continue
        val c = bitmap.getPixel(x, y)
        r += (c shr 16) and 0xff; g += (c shr 8) and 0xff; b += c and 0xff; n++
    }
    if (n == 0L) return null
    return android.graphics.Color.rgb((r / n).toInt(), (g / n).toInt(), (b / n).toInt())
}
