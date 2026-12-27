package io.github.fate_grand_automata.scripts.fgagent.account

/**
 * Where the buttons and numbers are on the screens of the Enhance menu.
 *
 * A long screen has them higher, and further to the right by a way of its own for each of them. So everything is measured from a word
 * beside it, and that is looked for first. What is `null` isn't there, or something covers it.
 *
 * All places are counted from the left end of the screen, like those that [MenuFinder] finds.
 */
internal class EnhancePlaces(private val menus: MenuFinder) {
    /** The button that raises */
    fun button(picture: MenuPicture) = menus.find(picture, MenuWord.Enhance, FOOT)

    /** The button that puts in what the game recommends */
    fun recommended(picture: MenuPicture) = menus.find(picture, MenuWord.Recommended, HEAD)

    /** The button beside it that takes everything out again */
    fun clear(picture: MenuPicture) = recommended(picture)?.beside(CLEAR_X)

    /** The middle of the icons of the three skills */
    fun skills(picture: MenuPicture) = menus.find(picture, MenuWord.OwnedSkills, HEAD)
        ?.let { label -> SKILLS_X.map { label.beside(it, SKILLS_Y) } }

    /** The last digit of the QP that the account has */
    fun qp(picture: MenuPicture) = menus.find(picture, MenuWord.OwnedQp, FOOT)?.beside(QP_X, QP_Y)

    /** The last digit of what the skill or the ascension takes, above that */
    fun neededQp(picture: MenuPicture) = menus.find(picture, MenuWord.NeededQp, FOOT)?.beside(NEEDED_QP_X, QP_Y)

    private fun Point.beside(x: Int, y: Int = 0) = copy(x = this.x + x, y = this.y + y)

    companion object {
        /** The rows where the words are looked for. Between 16:9 and 2340x1080 they move by 30 at the top and by 45 at the bottom. */
        val HEAD = 180..310
        val FOOT = 860..1080

        // From the middle of a word. The same at 1920x1080 and 2340x1080
        const val CLEAR_X = 190
        val SKILLS_X = listOf(-19, 413, 845)
        const val SKILLS_Y = 130
        const val QP_X = 416
        const val NEEDED_QP_X = 353
        const val QP_Y = -1
    }
}
