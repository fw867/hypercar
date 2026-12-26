package io.github.hypercar.carui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate

internal data class ThemeIllustration(
    val panel: WidgetBox, val width: Int, val height: Int, val layers: List<DrawingLayer>,
)
internal data class DrawingLayer(val day: Color, val night: Color, val commands: List<DrawingCommand>)
internal data class DrawingCommand(val op: String, val points: List<Int>)

// A closed, absolute path per fill. No transforms, references or executable SVG content.
internal fun parseDrawing(raw: String, width: Int, height: Int): List<DrawingCommand> {
    val tokens = raw.split(' ')
    require(tokens.first() == "M" && tokens.last() == "Z")
    val commands = mutableListOf<DrawingCommand>()
    var i = 0
    while (i < tokens.size) {
        val op = tokens[i++]
        val count = when (op) {
            "M" -> { require(commands.isEmpty()); 2 }
            "L" -> 2
            "Q" -> 4
            "C" -> 6
            "Z" -> { require(i == tokens.size && commands.size >= 2); 0 }
            else -> error("Unknown drawing command")
        }
        require(commands.size < 128 && i + count <= tokens.size)
        commands += DrawingCommand(op, List(count) { k ->
            val token = tokens[i++]
            require(token.length in 1..4 && token.all { it in '0'..'9' })
            token.toInt().also { require(it <= if (k % 2 == 0) width else height) }
        })
    }
    return commands
}

@Composable
internal fun rememberDrawing(art: ThemeIllustration) = remember(art) {
    art.layers.map { layer ->
        Path().apply {
            for ((op, points) in layer.commands) {
                fun f(i: Int) = points[i].toFloat()
                when (op) {
                    "M" -> moveTo(f(0), f(1))
                    "L" -> lineTo(f(0), f(1))
                    "Q" -> quadraticTo(f(0), f(1), f(2), f(3))
                    "C" -> cubicTo(f(0), f(1), f(2), f(3), f(4), f(5))
                    "Z" -> close()
                }
            }
        }
    }
}

internal fun DrawScope.drawIllustration(art: ThemeIllustration, paths: List<Path>, night: Boolean) {
    val factor = minOf(size.width / art.width, size.height / art.height)
    translate((size.width - art.width * factor) / 2, (size.height - art.height * factor) / 2) {
        scale(factor, pivot = Offset.Zero) {
            art.layers.forEachIndexed { i, layer -> drawPath(paths[i], if (night) layer.night else layer.day) }
        }
    }
}
