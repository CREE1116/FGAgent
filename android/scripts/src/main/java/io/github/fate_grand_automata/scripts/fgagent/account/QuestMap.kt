package io.github.fate_grand_automata.scripts.fgagent.account

import io.github.fate_grand_automata.scripts.fgagent.FarmQuest
import io.github.fate_grand_automata.scripts.fgagent.QuestAtlas
import io.github.fate_grand_automata.scripts.fgagent.QuestLetters
import io.github.fate_grand_automata.scripts.fgagent.ScreenLostException
import io.github.fate_grand_automata.scripts.hud.GrayImage
import io.github.fate_grand_automata.scripts.hud.findFast
import io.github.fate_grand_automata.scripts.hud.resizeArea
import io.github.fate_grand_automata.scripts.hud.round
import io.github.lib_automata.Pixels
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.seconds

/** @param pictures the bars of the banners by the number of their chapter, from a screen that is 360 pixels high */
class ChapterReader(pictures: Map<String, Pixels>) {
    private val bars = pictures.map { (war, picture) -> war.toInt() to GrayImage.of(picture) }

    /** The chapters on this part of the Terminal, each with the middle of its banner */
    fun read(picture: MenuPicture): Map<Int, Int> {
        val left = VIEW_X.first + picture.stage.shift(Side.Right)
        val area = picture.crop(left, VIEW_Y.first, VIEW_X.last - VIEW_X.first, VIEW_Y.last - VIEW_Y.first)
            .let { it.resizeArea(it.width / SCALE, it.height / SCALE) }

        return bars.mapNotNull { (war, bar) ->
            bar.findFast(area)?.takeIf { it.score >= MIN_SCORE }?.let {
                war to
                    VIEW_Y.first + (it.y + bar.height / 2) * SCALE
            }
        }.toMap()
    }

    private companion object {
        const val SCALE = 3

        /** The bars are 696 pixels wide, and always at the same place. */
        val VIEW_X = 1035..1755
        val VIEW_Y = 140..950

        /** Right ones have 0.88 or more, and others up to 0.49 */
        const val MIN_SCORE = 0.70
    }
}

/** Where a part of a map is: a point of the data at [x] and [y] times [SCALE] to the right and down of it */
data class MapOffset(val x: Int, val y: Int) {
    fun icon(place: QuestAtlas.Place) = x + (place.x * SCALE).round() to y + (place.y * SCALE).round() - LABEL_DOWN

    internal companion object {
        /** From the pixels of a map to a screen that is 1080 pixels high */
        const val SCALE = 1.875

        /** From the middle of the icon to that of the label */
        const val LABEL_DOWN = 100
    }
}

/**
 * Finds places on a map by the labels under them. The app knows all of their names and where they are to each other.
 *
 * @param letters those of the quests, which are smaller than these
 */
class PlaceReader(private val letters: QuestLetters) {
    /** What a label says if it is the one of a certain place: where the map is then */
    private class Fit(val offset: MapOffset, val score: Double)

    /**
     * In some chapters all names are nearly the same, so each of them fits every label. Which is which can only be told from where
     * the labels are to each other.
     *
     * @return `null` if too few labels are in view
     */
    fun locate(picture: MenuPicture, places: List<QuestAtlas.Place>): MapOffset? {
        val known = places.filter { letters.hasAll(it.name) }
        val ink = picture.ink(0, TOP, picture.stage.width, MenuStage.HEIGHT - TOP, LABEL)
        val labels = mutableListOf<Pair<Int, Int>>()
        for (place in known) {
            val name = letters.compose(place.name)
            val match = name.findFast(ink)?.takeIf { it.score >= MIN_SCORE } ?: continue
            val x = ((match.x + name.width / 2.0) / LABEL).round()
            val y = ((match.y + name.height / 2.0) / LABEL).round() + TOP
            if (labels.none { abs(it.first - x) <= OFF && abs(it.second - y) <= OFF }) labels += x to y
        }
        val fits = labels.map { (x, y) -> known.mapNotNull { fit(picture, it, x, y) } }

        /** One fit at most for each label */
        fun support(offset: MapOffset) =
            fits.mapNotNull { one -> one.filter { it.offset.isLike(offset) }.maxByOrNull { it.score } }

        val ways = fits.flatten().map { it.offset to support(it.offset) }
            .sortedByDescending { (_, support) -> support.sumOf { it.score } }
        val (offset, best) = ways.firstOrNull() ?: return null
        if (best.size < 2) {
            val other = ways.firstOrNull { !it.first.isLike(offset) }?.second?.sumOf { it.score } ?: 0.0
            if (best.single().score < MIN_ALONE || best.single().score - other < CLEARLY) return null
        }

        return MapOffset(best.sumOf { it.offset.x } / best.size, best.sumOf { it.offset.y } / best.size)
    }

    private fun MapOffset.isLike(other: MapOffset) = abs(x - other.x) <= OFF && abs(y - other.y) <= OFF

    /** Whether the label is there. A place that is not open yet has none. */
    fun shows(picture: MenuPicture, place: QuestAtlas.Place, offset: MapOffset): Boolean {
        if (!letters.hasAll(place.name)) return false
        val (x, icon) = offset.icon(place)

        return fit(picture, place, x, icon + MapOffset.LABEL_DOWN) != null
    }

    /** @param x the middle of the label, and [y], or close to it */
    private fun fit(picture: MenuPicture, place: QuestAtlas.Place, x: Int, y: Int): Fit? {
        val name = letters.compose(place.name)
        val left = x - (name.width / 2.0 / LABEL).round() - AROUND
        val top = y - (name.height / 2.0 / LABEL).round() - AROUND
        // A part of it may be beyond the edge
        val fromX = max(left, 0)
        val fromY = max(top, 0)
        val width = (name.width / LABEL).round() + 2 * AROUND - (fromX - left)
        val height = (name.height / LABEL).round() + 2 * AROUND - (fromY - top)
        val match = name.findFast(picture.ink(fromX, fromY, width, height, LABEL)) ?: return null
        if (match.score < MIN_SCORE) return null

        return Fit(
            MapOffset(
                (fromX + (match.x + name.width / 2.0) / LABEL - place.x * MapOffset.SCALE).round(),
                (fromY + (match.y + name.height / 2.0) / LABEL - place.y * MapOffset.SCALE).round(),
            ),
            match.score,
        )
    }

    /**
     * Which of the free quests in the list has this name. If the place has only one, its name just has to be possible.
     *
     * @param others the names of the other quests here
     */
    fun row(
        picture: MenuPicture,
        rows: List<FreeQuestReader.Row>,
        name: String,
        others: List<String>,
    ): FreeQuestReader.Row? {
        if (!letters.hasAll(name)) return null
        val (row, score) = rows.map { it to score(picture, it, name) }.maxByOrNull { it.second } ?: return null
        val other = others.filter(letters::hasAll).maxOfOrNull { score(picture, row, it) } ?: 0.0

        return row.takeIf { score >= MIN_NAME && score > other }
    }

    private fun score(picture: MenuPicture, row: FreeQuestReader.Row, name: String): Double {
        val ink = picture.ink(row.nameX, row.nameY, FreeQuestReader.NAME_WIDTH, FreeQuestReader.NAME_HEIGHT, NAME)

        return letters.compose(name).findFast(ink)?.score ?: 0.0
    }

    internal companion object {
        /** From 1080 pixels to the size of the letters, which have 28 of them in the list and 37 on the map */
        const val NAME = 2 / 3.0
        private const val LABEL = NAME * 28 / 37

        /** Below the title */
        private const val TOP = 110

        /** Right ones have 0.72 or more, and wrong ones up to 0.76 */
        private const val MIN_SCORE = 0.55
        private const val MIN_ALONE = 0.70

        /** How much better the only label has to fit one place than any other */
        private const val CLEARLY = 0.08
        private const val OFF = 12

        /** How far a label may be from where it should be */
        private const val AROUND = 16

        /** 0.79, and up to 0.63 for others */
        private const val MIN_NAME = 0.60
    }
}

/**
 * How white this part is, at another size. Letters are white on something dark or on a strong color.
 *
 * @param step from a screen of 1080 pixels to the new size. Up to 1
 */
internal fun MenuPicture.ink(x: Int, y: Int, width: Int, height: Int, step: Double): GrayImage {
    val left = max((x * scale).round(), 0)
    val top = max((y * scale).round(), 0)
    val right = min(((x + width) * scale).round(), screen.width)
    val bottom = min(((y + height) * scale).round(), screen.height)
    if (right <= left || bottom <= top) return GrayImage(0, 0, FloatArray(0))
    val columns = right - left
    val part = GrayImage(
        columns,
        bottom - top,
        FloatArray(columns * (bottom - top)) { i ->
            val (px, py) = left + i % columns to top + i / columns
            max(minOf(screen[px, py, 0], screen[px, py, 1], screen[px, py, 2]) - FLOOR, 0).toFloat()
        },
    )

    return part.resizeArea(
        max((columns / scale * step).round(), 1),
        max(((bottom - top) / scale * step).round(), 1),
    )
}

/** 0..255, as in the letters of [QuestLetters] */
private const val FLOOR = 50

/**
 * Opens a certain free quest: its chapter on the Terminal, its place on the map, and its row in the list there. That costs
 * nothing: AP is spent when the quest starts.
 *
 * @param isOpen whether the support screen is there, or the list that comes instead if there is too little AP
 */
class FarmWalk(
    map: MapScreen,
    menus: MenuFinder,
    private val chapters: ChapterReader,
    private val places: PlaceReader,
    private val lists: FreeQuestReader,
    private val atlas: QuestAtlas,
    isOpen: () -> Boolean,
) : MapWalk(map, menus, isOpen) {
    /** The chapters that are on the Terminal */
    fun chapters(): Set<Int> = buildSet {
        search {
            addAll(it.keys)
            null
        }
    }

    /** @return `false` if it isn't there. Perhaps the story has not come that far. */
    fun open(quest: FarmQuest.Free): Boolean {
        val banner = search { it[quest.war]?.takeIf { y -> y in BANNERS } } ?: return false
        screen.tap(screen.stage.x(Point(BANNER_X, 0, Side.Right)), banner)
        screen.wait(2.seconds)
        waitFor(listOf(MenuMark.ToTerminal), OPEN_LOOKS)
        // It moves to the last place
        screen.wait(2.seconds)
        if (!openPlace(quest)) return false

        return openQuest(quest)
    }

    /** Goes over the list of chapters, from the oldest one on, until [find] has found something. */
    private fun <T : Any> search(find: (Map<Int, Int>) -> T?): T? {
        toMenu(MenuMark.TitleTerminal, TERMINAL)
        tap(LIST_END)
        screen.wait(1.seconds)
        repeat(MAX_PAGES) {
            waitFor(MenuMark.TitleTerminal)
            // While the list moves, two looks differ
            val seen = steady { chapters.read(it) } ?: throw ScreenLostException("The list of chapters does not stop")
            find(seen)?.let { return it }
            // Everything above it is no chapter of the story
            if (shot().shows(MenuMark.EntryGate)) return null
            screen.swipe(screen.stage.x(Point(BANNER_X, 0, Side.Right)), 400, 760)
            screen.wait(AFTER_MOVE)
        }

        return null
    }

    /** Moves the map until the place is in view, and taps it. */
    private fun openPlace(quest: FarmQuest.Free): Boolean {
        val all = atlas.wars.first { it.war == quest.war }.places.filter { it.map == quest.place.map }
        // Where it should be after the last move, for a part of the map without labels
        var guess: MapOffset? = null
        var looks = 0
        repeat(MAX_MOVES) {
            val picture = shot()
            val offset = places.locate(picture, all) ?: guess
            if (offset == null) {
                // Perhaps there are more labels beside it
                val (dx, dy) = LOOK_AROUND.getOrNull(looks++) ?: return false
                move(dx, dy)
                return@repeat
            }
            val (x, y) = offset.icon(quest.place)
            if (isFree(x, y) && isFree(x, y + MapOffset.LABEL_DOWN)) {
                if (!places.shows(picture, quest.place, offset)) return false
                screen.tap(x, y)
                screen.wait(1.seconds)

                return appears(listOf(MenuMark.CloseList)) != null
            }
            val dx = (screen.stage.width / 2 - x).coerceIn(-STEP_X, STEP_X)
            val dy = (MIDDLE_Y - y).coerceIn(-STEP_Y, STEP_Y)
            // At the end of the map the place may be behind a button, and then it can't be tapped
            if (!move(dx, dy)) return false
            guess = MapOffset(offset.x + dx, offset.y + dy)
        }

        return false
    }

    private fun openQuest(quest: FarmQuest.Free): Boolean {
        val others = quest.place.quests.map { it.name } - quest.quest.name
        var before: Look? = null
        repeat(MAX_PAGES) {
            val picture = shot()
            val row = places.row(picture, lists.rows(picture), quest.quest.name, others)
            if (row != null) {
                start(row.x, row.y)
                return true
            }
            val now = Look(picture.crop(screen.stage.x(Point(1100, 0, Side.Right)), 150, 500, 850))
            if (before?.isLike(now) == true) return false
            before = now
            scrollQuests()
        }

        return false
    }

    private companion object {
        const val MAX_MOVES = 12
        const val MAX_PAGES = 40

        // How far the map goes at once
        const val STEP_X = 800
        const val STEP_Y = 330
        val LOOK_AROUND = listOf(STEP_X / 2 to 0, 0 to -STEP_Y, -STEP_X to 0, 0 to 2 * STEP_Y)

        /** The lower end of the scroll bar */
        val LIST_END = Point(1886, 870, Side.Right)
        const val BANNER_X = 1395

        /** Where a banner can be tapped */
        val BANNERS = 170..860
    }
}
