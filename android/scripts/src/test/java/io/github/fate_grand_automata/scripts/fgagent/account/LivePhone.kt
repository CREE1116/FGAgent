package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.safety.ScreenFence
import io.github.lib_automata.Pixels
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.awt.image.BufferedImage
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.time.Duration

/**
 * The real game on an emulator, through adb. With it a walk of the app can be tried as it is, in any shape of the screen
 * (`adb shell wm size 1080x2340`), and without installing the app.
 *
 * Tests with it do something in a real account. So they are skipped unless the environment variable `LIVE_ADB` says where adb
 * is and `LIVE_SERIAL` which device it is. With `LIVE_KEEP`, all that it sees goes into that folder.
 */
class LivePhone : MapScreen {
    private val adb: String? = System.getenv("LIVE_ADB")
    private val serial: String? = System.getenv("LIVE_SERIAL")

    init {
        assumeTrue(adb != null && serial != null) { "No game to try this in" }
    }

    /** How many pixels of the device are one of [MenuPicture] */
    private val zoom by lazy { capture().height / MenuStage.HEIGHT.toDouble() }

    override val stage by lazy { look().stage }

    private fun run(vararg command: String): ByteArray {
        val process = ProcessBuilder(adb, "-s", serial, *command).redirectError(ProcessBuilder.Redirect.DISCARD).start()

        return process.inputStream.use { it.readBytes() }.also { process.waitFor() }
    }

    private class Capture(val width: Int, val height: Int, val data: ByteArray)

    private fun capture(): Capture {
        val bytes = run("exec-out", "screencap")
        val head = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val (width, height) = head.int to head.int

        return Capture(width, height, bytes.copyOfRange(bytes.size - width * height * 4, bytes.size))
    }

    /** As big as FGA makes its screenshots */
    override fun look(): MenuPicture {
        val capture = capture()
        val scale = capture.height / HEIGHT.toDouble()
        val width = (capture.width / scale).roundToInt()
        val data = ByteArray(width * HEIGHT * 3)
        for (y in 0 until HEIGHT) {
            for (x in 0 until width) {
                // The mean of what the pixel covers
                for (c in 0..2) data[(y * width + x) * 3 + c] = capture.mean(x * scale, y * scale, scale, 2 - c)
            }
        }

        return MenuPicture(Pixels(width, HEIGHT, data)).also { keep?.let { folder -> capture.saveTo(folder) } }
    }

    private val keep = System.getenv("LIVE_KEEP")?.let(::File)?.apply { mkdirs() }
    private var kept = 0

    private fun Capture.saveTo(folder: File) {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        fun at(i: Int) = data[i].toInt() and 0xff
        image.setRGB(
            0,
            0,
            width,
            height,
            IntArray(width * height) {
                (at(it * 4) shl 16) + (at(it * 4 + 1) shl 8) +
                    at(it * 4 + 2)
            },
            0,
            width,
        )
        ImageIO.write(image, "png", folder.resolve("%03d.png".format(kept++)))
    }

    private fun Capture.mean(left: Double, top: Double, size: Double, band: Int): Byte {
        var sum = 0.0
        var all = 0.0
        for (y in top.toInt()..(top + size - 1e-6).toInt().coerceAtMost(height - 1)) {
            val high = minOf(y + 1.0, top + size) - maxOf(y.toDouble(), top)
            for (x in left.toInt()..(left + size - 1e-6).toInt().coerceAtMost(width - 1)) {
                val part = high * (minOf(x + 1.0, left + size) - maxOf(x.toDouble(), left))
                sum += part * (data[(y * width + x) * 4 + band].toInt() and 0xff)
                all += part
            }
        }

        return (sum / all).roundToInt().toByte()
    }

    private val fence = ScreenFence(this)

    override fun tap(x: Int, y: Int) {
        fence.check(x, y)
        println("tap $x $y")
        run("shell", "input", "tap", "${(x * zoom).roundToInt()}", "${(y * zoom).roundToInt()}")
    }

    override fun swipe(x: Int, fromY: Int, toY: Int) = drag(x, fromY, x, toY)

    /** It rests at the end, so that the list doesn't go on by itself. */
    override fun drag(fromX: Int, fromY: Int, toX: Int, toY: Int) {
        // The game takes it for a tap
        if (abs(toX - fromX) + abs(toY - fromY) < 75) {
            fence.check(fromX, fromY)
            fence.check(toX, toY)
        }
        println("drag $fromX $fromY to $toX $toY")
        val places = (0..10).map {
            "${((fromX + (toX - fromX) * it / 10) * zoom).roundToInt()} ${((fromY + (toY - fromY) * it / 10) * zoom).roundToInt()}"
        }
        val steps = places.drop(1).joinToString("; ") { "input motionevent MOVE $it" }
        run(
            "shell",
            "input motionevent DOWN ${places.first()}; $steps; sleep 0.3; input motionevent UP ${places.last()}",
        )
    }

    override fun wait(duration: Duration) = Thread.sleep(duration.inWholeMilliseconds)

    private companion object {
        const val HEIGHT = 720
    }
}
