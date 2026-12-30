package io.github.fate_grand_automata.scripts.ai.laplace

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import io.github.fate_grand_automata.scripts.ai.AiAction
import io.github.fate_grand_automata.scripts.ai.AiBattleState
import io.github.fate_grand_automata.scripts.ai.AllyState
import io.github.fate_grand_automata.scripts.ai.Buff
import io.github.fate_grand_automata.scripts.ai.BuffKind
import io.github.fate_grand_automata.scripts.ai.EnemyState
import io.github.fate_grand_automata.scripts.ai.isStanding
import io.github.fate_grand_automata.scripts.contract.BattleAnswer
import io.github.fate_grand_automata.scripts.enums.CardTypeEnum
import io.github.fate_grand_automata.scripts.models.CommandCard
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.FloatBuffer
import java.nio.IntBuffer
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sign

/**
 * Runs ChaldeasNet v2 (Spatial Entity Transformer + Temporal Gated DeltaNet) directly on Android via ONNX Runtime.
 *
 * Maintains a 16 KB (1 x 4 x 32 x 32) associative GDN memory matrix across battle turns and automatically resets it
 * whenever a new battle starts (turn 1, wave 1, no selected cards after a later turn/wave).
 */
class ChaldeasV2Policy(model: ByteArray, private val lookup: V2Lookup) : PolicyInference {
    private val environment = OrtEnvironment.getEnvironment()
    private val session = OrtSession.SessionOptions().use { options ->
        options.setIntraOpNumThreads(2)
        environment.createSession(model, options)
    }

    /** Persistent GDN associative memory state: shape (1, 4, 32, 32) = 4,096 floats. */
    private var gdnState = FloatArray(GDN_STATE_SIZE)
    private var lastTurn = -1
    private var lastWave = -1

    override val obsSize: Int = ObsBuilder1611.SIZE

    override fun selectAction(obs338: FloatArray, mask56: BooleanArray): PolicyResult {
        error("ChaldeasV2Policy uses act(AiBattleState, legal) directly")
    }

    override fun act(state: AiBattleState, legal: List<AiAction>): BattleAnswer {
        require(legal.isNotEmpty()) { "No legal action" }

        // Auto-reset GDN temporal memory when a new battle starts
        if (state.turn < lastTurn || (state.turn == 1 && state.wave == 1 && (lastTurn > 1 || lastWave > 1))) {
            gdnState.fill(0f)
        }
        lastTurn = state.turn
        lastWave = state.wave

        val startNs = System.nanoTime()
        val (logits, value, nextState) = infer(state)
        val latencyMs = (System.nanoTime() - startNs) / 1e6
        gdnState = nextState

        // Score every legal AiAction using the 457-action logit vector
        val scored = legal.map { action -> action to scoreAction(action, state, legal, logits) }
        val (bestAction, bestLogit) = scored.maxBy { it.second }
        val confidence = (1.0 / scored.sumOf { exp((it.second - bestLogit).toDouble()) }).toFloat()
        val winProb = (1.0 / (1.0 + exp(-value[0].toDouble()))).toFloat()

        return BattleAnswer(
            bestAction,
            note = "(GDN %.0f%%, win %.0f%%, %.1f ms)".format(confidence * 100f, winProb * 100f, latencyMs),
        )
    }

    private fun scoreAction(action: AiAction, state: AiBattleState, legal: List<AiAction>, logits: FloatArray): Float =
        when (action) {
            is AiAction.ServantSkill -> {
                val idx = 336 + action.servantIdx.coerceIn(0, 2) * 27 +
                    action.skillIdx.coerceIn(0, 2) * 9 +
                    action.allyTargetIdx.coerceIn(0, 2) * 3
                logits[idx]
            }

            is AiAction.MasterSkill -> {
                val idx = 417 + action.skillIdx.coerceIn(0, 2) * 9 +
                    action.allyTargetIdx.coerceIn(0, 2) * 3
                logits[idx]
            }

            is AiAction.OrderChange -> {
                val ocSlot = (state.mysticCode?.orderChangeSkill ?: 2).coerceIn(0, 2)
                val idx = 417 + ocSlot * 9 +
                    action.frontIdx.coerceIn(0, 2) * 3 +
                    action.backIdx.coerceIn(0, 2)
                logits[idx]
            }

            is AiAction.SetTarget -> {
                val idx = 450 + action.enemyIdx.coerceIn(0, 5)
                logits[idx]
            }

            is AiAction.CommandCard, is AiAction.NoblePhantasm -> {
                val slot = cardSlotOf(action)
                val picked = state.selected.map(::pickedSlotOf)
                val allowed = buildSet {
                    addAll(picked)
                    for (a in legal) {
                        if (a is AiAction.CommandCard || a is AiAction.NoblePhantasm) add(cardSlotOf(a))
                    }
                }
                var best = Float.NEGATIVE_INFINITY
                val triples = lookup.triples
                for (i in triples.indices) {
                    val t = triples[i]
                    val t0 = t[0]
                    val t1 = t[1]
                    val t2 = t[2]
                    if (t0 !in allowed || t1 !in allowed || t2 !in allowed) continue
                    val matches = when (picked.size) {
                        0 -> t0 == slot
                        1 -> t0 == picked[0] && t1 == slot
                        else -> t0 == picked[0] && t1 == picked[1] && t2 == slot
                    }
                    if (matches && logits[i] > best) best = logits[i]
                }
                if (best == Float.NEGATIVE_INFINITY) -1e6f else best
            }
        }

    private fun cardSlotOf(action: AiAction): Int = when (action) {
        is AiAction.CommandCard -> action.handIdx.coerceIn(0, 4)
        is AiAction.NoblePhantasm -> 5 + action.servantIdx.coerceIn(0, 2)
        else -> 0
    }

    private fun pickedSlotOf(card: CommandCard): Int = when (card) {
        is CommandCard.Face -> (card.index - 1).coerceIn(0, 4)
        CommandCard.NP.A -> 5
        CommandCard.NP.B -> 6
        CommandCard.NP.C -> 7
    }

    private fun infer(state: AiBattleState): Triple<FloatArray, FloatArray, FloatArray> {
        val glob = FloatArray(GLOBAL_NUMBERS)
        val unitNumbers = FloatArray(TOTAL_UNITS * UNIT_NUMBERS)
        val unitClass = IntArray(TOTAL_UNITS)
        val unitAttr = IntArray(TOTAL_UNITS)
        val unitExists = ByteArray(TOTAL_UNITS)
        val unitEffects = IntArray(TOTAL_UNITS * 4)
        val buffs = IntArray(12 * MAX_BUFFS)
        val buffAmount = FloatArray(12 * MAX_BUFFS * 3)
        val buffMarks = IntArray(12 * MAX_BUFFS * 4)
        val who = IntArray(6)
        val master = IntArray(3)
        val owner = IntArray(5)
        val color = IntArray(5)
        val npColor = IntArray(3)
        val card = FloatArray(5 * 2)
        val codes = IntArray(5 * 2)

        // 1. Global features (25) matching chaldeas_net.GLOBAL_FIELDS
        glob[0] = small((state.wave - 1).toFloat())
        glob[1] = small(state.waves.toFloat())
        glob[2] = small(state.turn.toFloat())
        glob[3] = small(state.turn.toFloat())
        glob[4] = small(state.heldStars.toFloat())
        glob[5] = 0f
        glob[6] = small(state.target.toFloat())
        glob[7] = small(state.reserve.size.toFloat())
        glob[8] = small(state.nextWaveEnemyCount.toFloat())
        glob[9] = 0f
        for (i in 0 until 3) {
            val cd = state.masterCooldowns.getOrElse(i) { 99 }
            glob[10 + i] = small(cd.toFloat())
            glob[13 + i] = small(if (cd == 0) 1f else 0f)
            glob[18 + i] = small(10f)
        }
        glob[16] = 0f // spells
        glob[17] = small((3 - state.selected.size).coerceAtLeast(0).toFloat())

        // 2. Frontline allies (slots 0..2)
        for (i in 0 until 3) {
            val ally = state.front.getOrNull(i)
            if (ally != null && ally.isStanding()) {
                fillAlly(ally, i, unitNumbers, unitClass, unitAttr, unitExists, unitEffects, buffs, buffAmount)
                who[i] = (ally.servant.collectionNo % 1024).coerceAtLeast(0)
                npColor[i] = cardCode(ally.noblePhantasm.card)
            }
        }

        // 3. Active enemies (slots 3..8)
        for (i in 0 until 6) {
            val foe = state.enemies.getOrNull(i)
            if (foe != null && foe.isStanding()) {
                fillEnemy(foe, 3 + i, unitNumbers, unitClass, unitAttr, unitExists, buffs, buffAmount)
            }
        }

        // 4. Reserve allies (slots 9..11)
        for (i in 0 until 3) {
            val ally = state.reserve.getOrNull(i)
            if (ally != null && ally.isStanding()) {
                fillAlly(ally, 9 + i, unitNumbers, unitClass, unitAttr, unitExists, unitEffects, buffs, buffAmount)
                who[3 + i] = (ally.servant.collectionNo % 1024).coerceAtLeast(0)
            }
        }

        // 5. Upcoming wave HP summary into later unit slots (12..23 = 2 waves x 6 slots)
        for (wIdx in state.remainingWavesHp.indices) {
            if (wIdx >= 2) break
            val totalHp = state.remainingWavesHp[wIdx]
            if (totalHp <= 0) continue
            val uIdx = 12 + wIdx * 6
            unitExists[uIdx] = 1
            val base = uIdx * UNIT_NUMBERS
            unitNumbers[base + 0] = small(1f)
            unitNumbers[base + 2] = small(totalHp.toFloat())
            unitNumbers[base + 3] = small(totalHp.toFloat())
        }

        // 6. Master skills (default Combat Uniform id=20 if orderChange present else Chaldea id=1)
        val mcId = if (state.mysticCode?.orderChangeSkill != null) "20" else "1"
        val mcRows = lookup.mysticCodes[mcId]
        if (mcRows != null) {
            for (i in 0 until 3) master[i] = mcRows.getOrElse(i) { 0 }
        }

        // 7. Hand cards (5)
        for (i in 0 until 5) {
            val hc = state.hand.getOrNull(i)
            if (hc != null) {
                owner[i] = (hc.slot ?: 0).coerceIn(0, 2)
                color[i] = cardCode(hc.card)
                card[i * 2 + 0] = (hc.stars * 10).coerceIn(0, 100) / 100f
                val frontUnit = hc.slot?.let { state.front.getOrNull(it) }
                card[i * 2 + 1] = if (frontUnit == null || !state.isStunned(frontUnit)) 1f else 0f
            }
        }

        val tensors = LinkedHashMap<String, OnnxTensor>(17)
        try {
            tensors["global"] = fTensor(glob, 1, GLOBAL_NUMBERS.toLong())
            tensors["unit_numbers"] = fTensor(unitNumbers, 1, TOTAL_UNITS.toLong(), UNIT_NUMBERS.toLong())
            tensors["unit_class"] = iTensor(unitClass, 1, TOTAL_UNITS.toLong())
            tensors["unit_attribute"] = iTensor(unitAttr, 1, TOTAL_UNITS.toLong())
            tensors["unit_exists"] = bTensor(unitExists, 1, TOTAL_UNITS.toLong())
            tensors["unit_effects"] = iTensor(unitEffects, 1, TOTAL_UNITS.toLong(), 4)
            tensors["buffs"] = iTensor(buffs, 1, 12, MAX_BUFFS.toLong())
            tensors["buff_amount"] = fTensor(buffAmount, 1, 12, MAX_BUFFS.toLong(), 3)
            tensors["buff_marks"] = iTensor(buffMarks, 1, 12, MAX_BUFFS.toLong(), 4)
            tensors["who"] = iTensor(who, 1, 6)
            tensors["master"] = iTensor(master, 1, 3)
            tensors["owner"] = iTensor(owner, 1, 5)
            tensors["color"] = iTensor(color, 1, 5)
            tensors["np_color"] = iTensor(npColor, 1, 3)
            tensors["card"] = fTensor(card, 1, 5, 2)
            tensors["codes"] = iTensor(codes, 1, 5, 2)
            tensors["state_in"] = fTensor(gdnState, 1, 4, 32, 32)

            session.run(tensors, OUTPUTS).use { res ->
                val outLogits = FloatArray(457).also { (res["logits"].get() as OnnxTensor).floatBuffer.get(it) }
                val outVal = FloatArray(2).also { (res["value"].get() as OnnxTensor).floatBuffer.get(it) }
                val outState = FloatArray(GDN_STATE_SIZE).also {
                    (res["state_out"].get() as OnnxTensor).floatBuffer.get(it)
                }
                return Triple(outLogits, outVal, outState)
            }
        } finally {
            tensors.values.forEach { it.close() }
        }
    }

    private fun fillAlly(
        ally: AllyState,
        uIdx: Int,
        unitNumbers: FloatArray,
        unitClass: IntArray,
        unitAttr: IntArray,
        unitExists: ByteArray,
        unitEffects: IntArray,
        buffs: IntArray,
        buffAmount: FloatArray,
    ) {
        unitExists[uIdx] = 1
        val info = lookup.servants[ally.servant.id.toString()]
        unitClass[uIdx] = (info?.classId ?: classIdOf(ally.servant.className)) % 512
        unitAttr[uIdx] = (info?.attr ?: attrIdOf(ally.servant.attribute)) % 16

        val base = uIdx * UNIT_NUMBERS
        val npReady =
            ally.np >= 100.0 &&
                ally.buffs.none { it.kind == BuffKind.NP_SEAL || it.kind == BuffKind.STUN || it.kind == BuffKind.CHARM }
        val canAct = ally.buffs.none { it.kind == BuffKind.STUN || it.kind == BuffKind.CHARM }
        unitNumbers[base + 0] = small(1f) // exists
        unitNumbers[base + 1] = small(90f) // level
        unitNumbers[base + 2] = small(ally.hp.toFloat())
        unitNumbers[base + 3] = small(ally.maxHp.toFloat())
        unitNumbers[base + 4] = small(ally.atk.toFloat())
        unitNumbers[base + 5] = small((ally.np * 100.0).toFloat()) // chaldeas stores NP in 0..30000
        unitNumbers[base + 8] = small(ally.servant.rarity.toFloat())
        unitNumbers[base + 9] = small(if (npReady) 1f else 0f)
        unitNumbers[base + 10] = small(1f) // can_swap
        unitNumbers[base + 11] = small(if (canAct) 1f else 0f)
        unitNumbers[base + 12] = small(cardCode(ally.noblePhantasm.card).toFloat())
        unitNumbers[base + 13] = small(if (ally.noblePhantasm.features(ally.npLevel)[0] > 0.5f) 1f else 0f)
        for (k in 0 until 3) {
            val cd = ally.cooldowns.getOrElse(k) { 99 }
            val ready =
                cd == 0 &&
                    ally.buffs.none {
                        it.kind == BuffKind.SKILL_SEAL || it.kind == BuffKind.STUN ||
                            it.kind == BuffKind.CHARM
                    }
            unitNumbers[base + 15 + k] = small(cd.toFloat())
            unitNumbers[base + 18 + k] = small(if (ready) 1f else 0f)
            unitNumbers[base + 26 + k] = small(ally.skillLevels.getOrElse(k) { 10 }.toFloat())
        }
        unitNumbers[base + 21] = small(if (ally.buffs.any { it.kind == BuffKind.GUTS }) 1f else 0f)
        unitNumbers[base + 22] =
            small(if (ally.buffs.any { it.kind == BuffKind.INVULN || it.kind == BuffKind.SPECIAL_INVULN }) 1f else 0f)
        unitNumbers[base + 23] = small(if (ally.buffs.any { it.kind == BuffKind.EVADE }) 1f else 0f)
        unitNumbers[base + 24] = small(ally.buffs.size.toFloat())
        unitNumbers[base + 29] = small(ally.npLevel.toFloat())

        if (info != null) {
            for (k in 0 until 3) {
                val lv = ally.skillLevels.getOrElse(k) { 10 }
                unitEffects[uIdx * 4 + k] = if (lv >= 6) info.sk10.getOrElse(k) { 0 } else info.sk1.getOrElse(k) { 0 }
            }
            unitEffects[uIdx * 4 + 3] = if (ally.npLevel >= 3) info.np5 else info.np1
        }
        fillBuffs(ally.buffs, uIdx, isEnemy = false, buffs = buffs, buffAmount = buffAmount)
    }

    private fun fillEnemy(
        foe: EnemyState,
        uIdx: Int,
        unitNumbers: FloatArray,
        unitClass: IntArray,
        unitAttr: IntArray,
        unitExists: ByteArray,
        buffs: IntArray,
        buffAmount: FloatArray,
    ) {
        unitExists[uIdx] = 1
        unitClass[uIdx] = classIdOf(foe.className) % 512
        unitAttr[uIdx] = attrIdOf(foe.attribute) % 16

        val base = uIdx * UNIT_NUMBERS
        val canAct = foe.buffs.none { it.kind == BuffKind.STUN || it.kind == BuffKind.CHARM }
        unitNumbers[base + 0] = small(1f)
        unitNumbers[base + 2] = small(foe.hp.toFloat())
        unitNumbers[base + 3] = small(foe.maxHp.toFloat())
        unitNumbers[base + 4] = small(foe.atk.toFloat())
        unitNumbers[base + 6] = small(foe.charge.toFloat())
        unitNumbers[base + 7] = small(foe.maxCharge.toFloat())
        unitNumbers[base + 11] = small(if (canAct) 1f else 0f)
        unitNumbers[base + 13] = small(if (foe.npAoe) 1f else 0f)
        unitNumbers[base + 14] = small(foe.breakBarsRemaining.toFloat())
        unitNumbers[base + 21] = small(if (foe.buffs.any { it.kind == BuffKind.GUTS }) 1f else 0f)
        unitNumbers[base + 22] =
            small(if (foe.buffs.any { it.kind == BuffKind.INVULN || it.kind == BuffKind.SPECIAL_INVULN }) 1f else 0f)
        unitNumbers[base + 23] = small(if (foe.buffs.any { it.kind == BuffKind.EVADE }) 1f else 0f)
        unitNumbers[base + 24] = small(foe.buffs.size.toFloat())
        unitNumbers[base + 25] = small((foe.critRate * 1000.0).toFloat())
        fillBuffs(foe.buffs, uIdx, isEnemy = true, buffs = buffs, buffAmount = buffAmount)
    }

    private fun fillBuffs(list: List<Buff>, uIdx: Int, isEnemy: Boolean, buffs: IntArray, buffAmount: FloatArray) {
        val count = minOf(list.size, MAX_BUFFS)
        for (i in 0 until count) {
            val b = list[i]
            val slot = uIdx * MAX_BUFFS + i
            buffs[slot] = chaldeasBuffType(b.kind)
            buffAmount[slot * 3 + 0] = if (isEnemy) 0f else small((b.value * 1000.0).toFloat())
            buffAmount[slot * 3 + 1] = small(if (b.turns > 0) b.turns.toFloat() else 0f)
            buffAmount[slot * 3 + 2] = small((b.times ?: 0).toFloat())
        }
    }

    private fun fTensor(data: FloatArray, vararg shape: Long) =
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(data), shape)

    private fun iTensor(data: IntArray, vararg shape: Long) =
        OnnxTensor.createTensor(environment, IntBuffer.wrap(data), shape)

    private fun bTensor(data: ByteArray, vararg shape: Long) =
        OnnxTensor.createTensor(environment, ByteBuffer.wrap(data), shape, ai.onnxruntime.OnnxJavaType.BOOL)

    override fun close() = session.close()

    companion object {
        const val BUNDLED_V2_MODEL = "ai/laplace_v2_gdn.onnx"
        const val BUNDLED_V2_LOOKUP = "ai/v2_gdn_lookup.json"

        private const val GLOBAL_NUMBERS = 25
        private const val UNIT_NUMBERS = 33
        private const val TOTAL_UNITS = 24
        private const val MAX_BUFFS = 16
        private const val GDN_STATE_SIZE = 4 * 32 * 32
        private val OUTPUTS = setOf("logits", "value", "state_out")
        private val JSON = Json { ignoreUnknownKeys = true }

        fun load(openAsset: (String) -> InputStream): ChaldeasV2Policy {
            val model = openAsset(BUNDLED_V2_MODEL).use { it.readBytes() }
            val lookupText = openAsset(BUNDLED_V2_LOOKUP).use { it.readBytes().decodeToString() }
            val lookup = JSON.decodeFromString(V2Lookup.serializer(), lookupText)
            return ChaldeasV2Policy(model, lookup)
        }

        private fun small(x: Float): Float = sign(x) * ln(1f + abs(x)) / 8f

        private fun cardCode(card: CardTypeEnum): Int = when (card) {
            CardTypeEnum.Arts -> 1
            CardTypeEnum.Buster -> 2
            CardTypeEnum.Quick -> 3
            CardTypeEnum.Unknown -> 0
        }

        private fun classIdOf(name: String): Int = when (name.lowercase()) {
            "saber" -> 1
            "archer" -> 2
            "lancer" -> 3
            "rider" -> 4
            "caster" -> 5
            "assassin" -> 6
            "berserker" -> 7
            "shielder" -> 8
            "ruler" -> 9
            "alterego" -> 10
            "avenger" -> 11
            "mooncancer" -> 23
            "foreigner" -> 25
            "pretender" -> 28
            "beast" -> 33
            else -> 0
        }

        private fun chaldeasBuffType(kind: BuffKind): Int = when (kind) {
            BuffKind.ATK_UP -> 9
            BuffKind.ATK_DOWN -> 10
            BuffKind.NP_DMG_UP, BuffKind.NP_DMG_BOOST -> 15
            BuffKind.NP_DMG_DOWN -> 16
            BuffKind.DEF_UP -> 42
            BuffKind.DEF_DOWN -> 43
            BuffKind.BUSTER_UP, BuffKind.ARTS_UP, BuffKind.QUICK_UP -> 52
            BuffKind.CRIT_DMG_UP -> 18
            BuffKind.CRIT_DMG_DOWN -> 19
            BuffKind.POWER_UP -> 11
            BuffKind.CARD_RES_UP -> 105
            BuffKind.CARD_RES_DOWN -> 106
            BuffKind.DAMAGE_PLUS -> 13
            BuffKind.DAMAGE_CUT -> 14
            BuffKind.DAMAGE_TAKEN_PLUS -> 22
            BuffKind.IGNORE_DEF -> 121
            BuffKind.IGNORE_DAMAGE_CUT -> 193
            BuffKind.OVERCHARGE_UP -> 115
            BuffKind.HP_DRAIN -> 8
            BuffKind.NP_REGEN -> 5
            BuffKind.EVADE -> 24
            BuffKind.INVULN -> 26
            BuffKind.SPECIAL_INVULN -> 157
            BuffKind.TAUNT -> 38
            BuffKind.GUTS -> 37
            BuffKind.STUN, BuffKind.CHARM -> 32
            BuffKind.SKILL_SEAL -> 33
            BuffKind.NP_SEAL -> 34
            BuffKind.MAX_HP_UP -> 79
            BuffKind.NP_NEEDS_ALLY, BuffKind.OTHER -> 0
        }

        private fun attrIdOf(attr: String?): Int = when (attr?.lowercase()) {
            "human" -> 1
            "sky" -> 2
            "earth" -> 3
            "star" -> 4
            "beast" -> 5
            else -> 0
        }
    }
}

@Serializable
data class V2Lookup(
    @SerialName("n_rows") val nRows: Int,
    val triples: List<List<Int>>,
    val servants: Map<String, V2ServantEntry>,
    @SerialName("mystic_codes") val mysticCodes: Map<String, List<Int>>,
)

@Serializable
data class V2ServantEntry(
    val cno: Int = 0,
    val classId: Int = 0,
    val attr: Int = 0,
    val sk1: List<Int> = emptyList(),
    val sk10: List<Int> = emptyList(),
    val np1: Int = 0,
    val np5: Int = 0,
)
