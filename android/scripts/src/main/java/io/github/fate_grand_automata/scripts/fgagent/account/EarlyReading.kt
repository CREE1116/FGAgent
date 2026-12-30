package io.github.fate_grand_automata.scripts.fgagent.account

import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.ForkJoinPool
import java.util.concurrent.Future

/**
 * Reads a picture in the background, while the next one shows whether the list stands still. If it does, that is the page, and most
 * of it is read already. The list never goes on before its page is read, so a card that isn't certain can still be looked at again.
 */
internal class EarlyReading<T>(private val read: (MenuPicture) -> T) {
    private var begun: Pair<MenuPicture, Future<T>>? = null

    /** Only the last picture matters. */
    fun begin(picture: MenuPicture) {
        begun?.second?.cancel(true)
        begun = picture to ForkJoinPool.commonPool().submit(Callable { read(picture) })
    }

    /** Waits for it if it was begun with this very picture */
    fun of(picture: MenuPicture): T {
        val reading = begun?.takeIf { it.first === picture }?.second ?: return read(picture)

        return try {
            reading.get()
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        }
    }
}
