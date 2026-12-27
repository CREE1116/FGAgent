package io.github.fate_grand_automata.scripts.fgagent

import io.github.fate_grand_automata.scripts.enums.GameServer
import io.github.fate_grand_automata.scripts.fgagent.account.AccountSamples
import io.github.fate_grand_automata.scripts.hud.BattleSamples
import io.github.fate_grand_automata.scripts.locations.Locations
import io.github.lib_automata.Region
import io.github.lib_automata.Size
import org.junit.jupiter.api.DynamicTest.dynamicTest
import org.junit.jupiter.api.TestFactory
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** What FGA's own scripts for levels and skills look for, on both shapes of screen */
class EnhancementRegionTest {
    private enum class Mark(val file: String, val least: Double, val region: Locations.() -> Region) {
        Nobody("En/empty_enhance", .8, { emptyEnhanceRegion }),
        Skills("Kr/skill_menu_banner", .8, { enhancementBannerRegion }),
        Ascension("Kr/servant_ascension_banner", .7, { enhancementBannerRegion }),
        Grail("Kr/servant_palingenesis_banner", .7, { enhancementBannerRegion }),
        AutoSelect("Kr/servant_auto_select", .85, { servant.servantAutoSelectRegion }),
        AutoSelectOff("Kr/servant_auto_select_off", .85, { servant.servantAutoSelectRegion }),
        ToAscension("Kr/servant_ascension_redirect_from_menu", .8, {
            servant.servantRedirectCheckRegion(GameServer.Kr)
        }),
        ToGrail("Kr/servant_palingenesis_redirect_from_menu", .8, {
            servant.servantRedirectCheckRegion(GameServer.Kr)
        }),
        NoMaterials("Kr/skill_insufficient_mats", .8, { skill.insufficientMaterialsRegion }),
        NoQP("Kr/skill_insufficient_qp", .8, { skill.insufficientQPRegion }),
        Enhance("Kr/enhance", .8, { enhanceRegion }),
        EnhanceSmall("Kr/enhance_small", .8, { enhanceRegion }),
    }

    private fun screen(name: String) =
        BattleSamples.load(BattleSamples.local(AccountSamples.folder.resolve("fga-$name.png")))

    @TestFactory
    fun `marks of the windows`() = mapOf(
        "skills-empty" to setOf(Mark.Nobody, Mark.Skills, Mark.Enhance),
        "skills" to setOf(Mark.Skills, Mark.Enhance),
        // A button that is off is like a dark picture of one that is on
        "levels-empty" to setOf(Mark.Nobody, Mark.AutoSelect, Mark.AutoSelectOff, Mark.Enhance),
        "levels" to setOf(Mark.AutoSelect, Mark.Enhance),
        "skills-list" to emptySet(),
    ).flatMap { (name, expected) ->
        listOf(name, "$name-wide").map { file ->
            dynamicTest(file) {
                val screen = screen(file)
                val locations = locations(Size(screen.width, screen.height))
                val seen = Mark.entries.filter {
                    screen.score(BattleSamples.asset("${it.file}.png"), it.region(locations)) >= it.least
                }

                // It is one of the two sizes, or nearly both
                assertEquals(expected, seen.map { if (it == Mark.EnhanceSmall) Mark.Enhance else it }.toSet())
            }
        }
    }

    /** Where they were when each shape had its own place */
    @TestFactory
    fun `taps go to what was found`() = mapOf(
        "skills" to Pair(Mark.Skills, 585),
        "skills-wide" to Pair(Mark.Skills, 543),
    ).map { (file, expected) ->
        dynamicTest(file) {
            val (mark, levels) = expected
            val screen = screen(file)
            val locations = locations(Size(screen.width, screen.height))
            val (title) = assertNotNull(screen.match(BattleSamples.asset("${mark.file}.png"), mark.region(locations)))
            val button = listOf(Mark.Enhance, Mark.EnhanceSmall).firstNotNullOf {
                val found = screen.match(BattleSamples.asset("${it.file}.png"), it.region(locations))
                found?.takeIf { (_, score) -> score >= it.least }?.first
            }

            assertEquals(levels, locations.skill.skillLevelRegion(1, title, hasFormBar = false).y)
            val before = locations.enhancementClick
            assertTrue(abs(button.center.x - before.x) < 20 && abs(button.center.y - before.y) < 20, "$button $before")
        }
    }
}
