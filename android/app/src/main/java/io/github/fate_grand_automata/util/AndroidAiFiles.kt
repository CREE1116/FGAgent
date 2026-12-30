package io.github.fate_grand_automata.util

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.fate_grand_automata.R
import io.github.fate_grand_automata.data.GameData
import io.github.fate_grand_automata.data.GameParts
import io.github.fate_grand_automata.prefs.core.AccountBook
import io.github.fate_grand_automata.scripts.ai.ModelFiles
import io.github.fate_grand_automata.scripts.ai.laplace.ChaldeasV2Policy
import io.github.fate_grand_automata.scripts.ai.laplace.OnnxBattlePolicy
import io.github.fate_grand_automata.scripts.ai.laplace.PolicyInference
import io.github.fate_grand_automata.scripts.ai.sheba.DeckNet
import io.github.fate_grand_automata.scripts.fgagent.AiFiles
import io.github.fate_grand_automata.scripts.fgagent.BattleSetup
import io.github.fate_grand_automata.scripts.fgagent.BattleSetupException
import io.github.fate_grand_automata.scripts.fgagent.FaceBook
import io.github.fate_grand_automata.scripts.fgagent.ModelVersions
import io.github.fate_grand_automata.scripts.fgagent.StoryBattle
import io.github.fate_grand_automata.scripts.fgagent.decks.DeckFiles
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.io.InputStream
import javax.inject.Inject
import javax.inject.Singleton

/** The models that can be replaced */
enum class AiModel(internal val file: String) {
    /** Laplace, for the battles */
    Battle("model.onnx"),

    /** Sheba, for the parties */
    Parties("party_model.onnx"),
}

/**
 * The files of FGAgent. Those that can be replaced are in `Android/data/<app>/files/fgagent`:
 * - `battle.json`: what the screen doesn't show about a party or a quest, see [BattleSetup]
 * - `model.onnx`: plays instead of the model that comes with the app
 * - `party_model.onnx`: the same for the model that chooses parties
 * - `faces.bin`: faces of the servants instead of those in the app, for new servants
 * - `story/war_*.json`: battles of new chapters, or other ones instead of the file with the same name in the app
 */
@Singleton
class AndroidAiFiles @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val data: GameData,
    private val accounts: AccountBook,
) : AiFiles,
    ModelFiles,
    DeckFiles {
    private val parts = GameParts(data)
    private val folder get() = File(context.getExternalFilesDir(null), "fgagent").apply { mkdirs() }
    private val setupFile get() = File(folder, "battle.json")

    /** Not for the user, and every account has its own */
    private val lastPartyFile get() = File(accounts.folder, "last_party.json")
    private val storyFolder get() = File(folder, "story").apply { mkdirs() }
    private val userModel get() = userModel(AiModel.Battle)
    private fun userModel(model: AiModel) = File(folder, model.file).takeIf { it.isFile }

    override val tables by data.made { parts.tables }

    override val faces by data.made {
        val added = File(folder, "faces.bin").takeIf { it.isFile }
        try {
            added?.let { FaceBook(it.readBytes()) } ?: parts.faces
        } catch (e: IllegalArgumentException) {
            throw BattleSetupException(
                context.getString(R.string.ai_battle_bad_faces, added?.name ?: GameParts.FACES),
                e,
            )
        }
    }

    private val modelBook by data.made { parts.modelBook }

    private val bundledVersions by data.made {
        fun version(path: String) =
            modelBook.find(data.read(path))?.text ?: context.getString(R.string.laplace_model_unknown)

        ModelVersions(
            laplace = version(OnnxBattlePolicy.BUNDLED_MODEL),
            sheba = version(GameParts.DECK_NET),
            trismegistus = version(GameParts.GROWTH_NET),
        )
    }

    /** `null` if the user hasn't chosen a file */
    private fun ownVersion(model: AiModel) = userModel(model)?.let {
        context.getString(
            R.string.laplace_model_own,
            modelBook.find(it.readBytes())?.text ?: context.getString(R.string.laplace_model_unknown),
        )
    }

    /** Reads the whole files, so it isn't for the main thread. */
    override val modelVersions
        get() = bundledVersions.let {
            it.copy(
                laplace = ownVersion(AiModel.Battle) ?: it.laplace,
                sheba = ownVersion(AiModel.Parties) ?: it.sheba,
            )
        }

    override val questLetters by data.made { parts.questLetters }

    override val battleNames by data.made { parts.battleNames }

    override val missions by data.made { parts.missions }

    override val deckBook by data.made { parts.deckBook }

    override val deckStories by data.made { parts.deckStories }

    override val sideQuests by data.made { parts.sideQuests }

    override val growthCosts by data.made { parts.growthCosts }

    override fun openDeckNet() = userModel(AiModel.Parties)?.let { DeckNet(it.readBytes()) } ?: parts.openDeckNet()

    override fun openGrowthNet() = parts.openGrowthNet()

    /** Whether the user has replaced this one */
    fun hasOwn(model: AiModel) = userModel(model) != null

    /**
     * @return what kind of model this is
     * @throws BattleSetupException if it is none of them. The one from before stays then.
     */
    fun useModel(open: () -> InputStream): AiModel {
        val new = File(folder, "model.part")
        try {
            open().use { from -> new.outputStream().use { from.copyTo(it) } }
            val kind = try {
                OnnxBattlePolicy.load(new.path, data::open).close()
                AiModel.Battle
            } catch (e: IllegalArgumentException) {
                Timber.d(e, "Not a model for battles")
                DeckNet(new.readBytes()).close()
                AiModel.Parties
            }
            if (!new.renameTo(File(folder, kind.file))) throw IOException("Can't save the model")

            return kind
        } catch (e: Exception) {
            // The runtime has its own exceptions for each way in which a file can be wrong
            throw BattleSetupException(context.getString(R.string.ai_battle_bad_model), e)
        } finally {
            new.delete()
        }
    }

    fun useBundledModel(model: AiModel) {
        userModel(model)?.delete()
    }

    override fun setup() = setupFile.takeIf { it.isFile }?.let { BattleSetup.parse(it.readText()) }

    override fun lastParty() = try {
        lastPartyFile.takeIf { it.isFile }?.let { BattleSetup.parse(it.readText()) }
    } catch (e: BattleSetupException) {
        Timber.w(e, "The last party is from another version of the app")
        null
    }

    override fun remember(party: BattleSetup) = lastPartyFile.writeText(party.toJson())

    override val storyBattles: List<StoryBattle>
        get() {
            val known = data.names(GameParts.STORY).associateWith { name -> { parts.storyBattles(name) } }
            val added = storyFolder.listFiles { file -> file.extension == "json" }.orEmpty()
                .associate { file -> file.name to { StoryBattle.parse(file.readText()) } }

            return (known + added).toSortedMap().flatMap { (name, read) ->
                try {
                    read()
                } catch (e: IllegalArgumentException) {
                    throw BattleSetupException(context.getString(R.string.ai_battle_bad_story_file, name), e)
                }
            }
        }

    override fun openPolicy(): PolicyInference = if (userModel?.path.isNullOrBlank()) {
        ChaldeasV2Policy.load(data::open)
    } else {
        OnnxBattlePolicy.load(userModel?.path, data::open)
    }
}
