package io.github.fate_grand_automata.scripts.fgagent.account

/** To the Terminal, from any screen of the menus that is known here */
class TerminalWalk(screen: MenuScreen, menus: MenuFinder) : MenuWalk(screen, menus) {
    fun open() = toMenu(MenuMark.TitleTerminal, TERMINAL)

    /**
     * Only from a menu that has nothing to do with quests, such as those to enhance and the missions.
     *
     * @return whether it was one of these
     */
    fun leave(): Boolean {
        val picture = screen.look()
        if (MissionReader.tab(picture) != null) {
            tap(CLOSE)
            waitFor(MenuMark.TitleTerminal)

            return true
        }
        if (ELSEWHERE.none { picture.shows(it) }) return false
        open()

        return true
    }

    private companion object {
        val ELSEWHERE = MenuMark.titles - MenuMark.TitleTerminal - MenuMark.TitleGate - MenuMark.TitleDaily
    }
}
