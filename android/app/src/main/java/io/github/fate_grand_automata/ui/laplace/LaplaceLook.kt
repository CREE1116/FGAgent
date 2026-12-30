package io.github.fate_grand_automata.ui.laplace

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Outline
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawOutline
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.addPathNodes
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The look of the pages (`assets/laplace/app.css`), for what the app itself draws over the game: white plates with notched corners
 * and an edge of pale gold, long hexagons, and diamonds.
 */
object LaplaceLook {
    val ink = Color(0xFF0B2140)
    val muted = Color(0xFF465C73)
    val rule = Color(0xFFC3D2DF)
    val blue = Color(0xFF0B5CB8)
    val bad = Color(0xFFA3202B)

    /** The second, thinner line along an edge */
    val innerEdge = Color(0xFF9DB4C8)

    /** Below what is read from the game all the time, so it is the same by day and by night */
    val night = Color(0xF0061630)
    val onNight = Color.White
    val onNightMuted = Color(0xFFC4DAED)
    val lit = Color(0xFF7AD7FF)
    val unlit = Color(0x66C8E2F6)

    /** How everything moves that comes up, as in the pages */
    val settles = CubicBezierEasing(.2f, .8f, .2f, 1f)

    val gold = Brush.linearGradient(
        0f to Color(0xFFFBF5DE),
        .35f to Color(0xFFD8C78F),
        .6f to Color(0xFFF6EDCB),
        1f to Color(0xFFA8945A),
    )
    val silver = Brush.linearGradient(
        0f to Color.White,
        .35f to Color(0xFFA9BBCA),
        .6f to Color(0xFFEAF1F6),
        1f to Color(0xFF73889B),
    )
    val paper = Brush.verticalGradient(listOf(Color.White, Color(0xFFE9F0F6)))
    val button = Brush.verticalGradient(listOf(Color(0xFF2E7FE0), Color(0xFF0F50AE)))
    val navy = Brush.verticalGradient(listOf(Color(0xFF12407C), Color(0xFF0A2750)))
    val ice = Brush.verticalGradient(listOf(Color.White, Color(0xFFDCE7EF)))

    /** For names and numbers. The pages bring the font. */
    @Composable
    fun serif(): FontFamily {
        val assets = LocalContext.current.assets

        return remember(assets) { FontFamily(Font("laplace/hahmlet.ttf", assets, FontWeight.Bold)) }
    }
}

/**
 * What differs between day and night around the globe: part 2 of the story with its ice and its bleached Earth, and part 1 with
 * a lit CHALDEAS. The globe itself comes from the resources, which differ in the same way.
 */
class GlobeLook private constructor(
    val disc: Color,
    val marks: Color,
    val lit: Color,
    val diamond: Brush,
    val icon: Color,
) {
    companion object {
        private val day = GlobeLook(
            disc = Color(0xFFF3F8FB),
            marks = Color(0xFF54809D),
            lit = Color(0xFF1566C4),
            diamond = LaplaceLook.ice,
            icon = Color(0xFF405A71),
        )
        private val night = GlobeLook(
            disc = Color(0xFF0A2A58),
            marks = Color(0xFFBFE4FF),
            lit = LaplaceLook.lit,
            diamond = LaplaceLook.navy,
            icon = Color.White,
        )

        fun of(isDark: Boolean) = if (isDark) night else day
    }
}

/** A rectangle with a quarter of a circle cut out of each corner. @param inset how far inside the edge it runs */
class NotchedShape(private val radius: Dp, private val inset: Dp = 0.dp) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val (cut, from) = with(density) { radius.toPx() to inset.toPx() }
        val right = size.width - from
        val bottom = size.height - from
        fun Path.cut(x: Float, y: Float, start: Float) = arcTo(Rect(Offset(x, y), cut), start, -90f, false)

        return Outline.Generic(
            Path().apply {
                moveTo(from + cut, from)
                lineTo(right - cut, from)
                cut(right, from, 180f)
                lineTo(right, bottom - cut)
                cut(right, bottom, 270f)
                lineTo(from + cut, bottom)
                cut(from, bottom, 0f)
                lineTo(from, from + cut)
                cut(from, from, 90f)
                close()
            },
        )
    }
}

/** A long hexagon, for buttons */
class HexagonShape(private val inset: Dp = 0.dp) : Shape {
    override fun createOutline(size: Size, layoutDirection: LayoutDirection, density: Density): Outline {
        val from = with(density) { inset.toPx() }
        val middle = size.height / 2
        val point = middle * .62f

        return Outline.Generic(
            Path().apply {
                // The slanted sides are as far inside as the straight ones
                val tip = from * 1.18f
                val shoulder = point + from * .55f
                moveTo(tip, middle)
                lineTo(shoulder, from)
                lineTo(size.width - shoulder, from)
                lineTo(size.width - tip, middle)
                lineTo(size.width - shoulder, size.height - from)
                lineTo(shoulder, size.height - from)
                close()
            },
        )
    }
}

/** @param radius from the middle to each corner */
fun diamond(middle: Offset, radius: Float) = Path().apply {
    moveTo(middle.x, middle.y - radius)
    lineTo(middle.x + radius, middle.y)
    lineTo(middle.x, middle.y + radius)
    lineTo(middle.x - radius, middle.y)
    close()
}

/** A small one of gold, that ends a line */
fun DrawScope.stud(middle: Offset, radius: Float) {
    val area = Offset(radius, radius)
    val gold = Brush.linearGradient(
        listOf(Color(0xFFFBF5DE), Color(0xFFD8C78F), Color(0xFFA8945A)),
        middle - area,
        middle + area,
    )
    drawPath(diamond(middle, radius), gold)
    drawPath(diamond(middle, radius), Color(0xFF8C7A47), style = Stroke(radius * .14f))
}

/** A framed diamond over the whole size, which holds a symbol */
fun DrawScope.gem(edge: Brush, fill: Brush, inner: Color = Color(0xFFBFE0FF)) {
    val radius = size.minDimension / 2
    drawPath(diamond(center, radius), edge)
    drawPath(diamond(center, radius * .89f), fill)
    drawPath(diamond(center, radius * .77f), inner, style = Stroke(.8.dp.toPx()))
}

/** The line below a title */
@Composable
fun Ornament(modifier: Modifier = Modifier) {
    Box(
        modifier
            .fillMaxWidth()
            .height(10.dp)
            .drawBehind {
                val middle = size.height / 2
                drawLine(LaplaceLook.innerEdge, Offset(0f, middle), Offset(size.width, middle), 1.dp.toPx())
                drawLine(LaplaceLook.blue, Offset(14.dp.toPx(), middle), Offset(76.dp.toPx(), middle), 1.6.dp.toPx())
                stud(Offset(4.5.dp.toPx(), middle), 4.5.dp.toPx())
            },
    )
}

/** The button of the pages that starts something */
@Composable
fun HexagonButton(
    text: String,
    icon: ImageVector,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val touches = remember { MutableInteractionSource() }
    val isPressed by touches.collectIsPressedAsState()

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        modifier = modifier
            .graphicsLayer {
                val scale = if (isPressed) .97f else 1f
                scaleX = scale
                scaleY = scale
                alpha = if (enabled) 1f else .45f
            }
            .clickable(touches, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .height(46.dp)
            .widthIn(min = 136.dp)
            .drawBehind {
                fun outline(inset: Dp) = HexagonShape(inset).createOutline(size, layoutDirection, this)
                drawOutline(outline(1.dp), LaplaceLook.button)
                drawOutline(outline(1.dp), LaplaceLook.gold, style = Stroke(2.dp.toPx()))
                drawOutline(outline(4.5.dp), Color(0xFFBFE0FF), alpha = .8f, style = Stroke(.8.dp.toPx()))
            }
            .padding(horizontal = 24.dp),
    ) {
        Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
        Text(text, color = Color.White, fontFamily = LaplaceLook.serif(), fontSize = 17.sp, maxLines = 1)
    }
}

/** Those of the pages, which the icons of FGA don't have */
object LaplaceIcons {
    val play = icon("play", "M8 5l11 7-11 7z", isFilled = true)
    val pause = icon("pause", "M7 5h4v14H7zM13 5h4v14h-4z", isFilled = true)
    val stop = icon("stop", "M6.5 6.5h11v11h-11z", isFilled = true)
    val check = icon("check", "M5 12.5l4.7 4.7L19.5 7")
    val log = icon("log", "M6 4h12v16H6zM9 9h6M9 13h6")
    val story = icon("story", "M12 6.5C10 5 7 4.6 4 5v13c3-.4 6 0 8 1.5 2-1.5 5-1.9 8-1.5V5c-3-.4-6 0-8 1.5zM12 6.5v13")
    val quartz = icon("quartz", "M12 3l3.2 6.2L21 12l-5.8 2.8L12 21l-3.2-6.2L3 12l5.8-2.8zM8.8 9.2h6.4L12 14.8z")
    val interludes = icon(
        "interludes",
        "M19 20H7a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h12zM19 16H7a2 2 0 0 0-2 2M12 6.4l2.6 3.4-2.6 3.4-2.6-3.4z",
    )
    val daily = icon("daily", "M4.5 5.5h15v14.5h-15zM4.5 10h15M8.5 3v4.5M15.5 3v4.5M9 14.8l2.2 2.2 4-4")
    val battle = icon("battle", "M4 4l11 11M20 4L9 15M5.5 13.5l5 5M18.5 13.5l-5 5M4 20l3-3M20 20l-3-3")
    val farm = icon(
        "farm",
        "M5 11a7 7 0 0 1 12.5-4L20 9.5M20 5v4.5h-4.5M19 13a7 7 0 0 1-12.5 4L4 14.5M4 19v-4.5h4.5",
    )
    val party = icon(
        "party",
        "M12 11.5a3.2 3.2 0 1 0 0-6.4 3.2 3.2 0 0 0 0 6.4zM5.5 20c0-3.6 2.9-5.6 6.5-5.6s6.5 2 6.5 5.6" +
            "M4.5 11a2 2 0 1 0 0-4M19.5 11a2 2 0 1 1 0-4",
    )
    val account = icon("account", "M7 3h10l3 3v15H4V6zM8 17h8M12 7.5a2.5 2.5 0 1 0 0 5 2.5 2.5 0 0 0 0-5z")

    // For the scripts of FGA
    val summon = icon("summon", "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18zM12 6l5.2 9H6.8zM12 18l-5.2-9h10.4z")
    val lottery =
        icon("lottery", "M12 3a9 9 0 1 0 0 18 9 9 0 0 0 0-18zM12 3v18M3 12h18M5.6 5.6l12.8 12.8M18.4 5.6L5.6 18.4")
    val presents = icon(
        "presents",
        "M4.5 11h15v9h-15zM3 7.5h18V11H3zM12 7.5V20M12 7.5C10.5 3.5 6.5 3.5 7 6c.3 1.2 2.3 1.5 5 1.5" +
            "C14.7 7.5 16.7 7.2 17 6c.5-2.5-3.5-2.5-5 1.5",
    )

    val levels = icon("levels", "M5 12l7-7 7 7M5 19l7-7 7 7")
    val skills = icon("skills", "M12 2.8l8 4.6v9.2l-8 4.6-8-4.6V7.4zM12 16V8.5M8.8 11.7L12 8.5l3.2 3.2")
    val essences = icon("essences", "M6 3.5h12v17H6zM12 8l1.2 2.8L16 12l-2.8 1.2L12 16l-1.2-2.8L8 12l2.8-1.2z")

    private fun icon(name: String, path: String, isFilled: Boolean = false): ImageVector {
        val white = SolidColor(Color.White)

        return ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f)
            .addPath(
                addPathNodes(path),
                fill = white.takeIf { isFilled },
                stroke = white.takeIf { !isFilled },
                strokeLineWidth = 1.7f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
            )
            .build()
    }
}
