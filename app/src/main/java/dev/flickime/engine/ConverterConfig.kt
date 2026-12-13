package dev.flickime.engine

/**
 * The tuning of [Converter]: every knob that was measured over the releases, with the measurement in its comment.
 * The defaults are what the app runs. The eval harness reads `EVAL_*` overrides with [fromEnv]; nothing in the app
 * reads the environment. [Converter.config] is swapped as a whole (`copy`) to change a knob.
 */
data class ConverterConfig(
    /** Kana numbers become digit nodes in the lattice ([JaNumbers]); cost = numberCost + numberCostPerChar per kana. */
    val numbers: Boolean = true,
    val numberCost: Int = 4000,
    val numberCostPerChar: Int = 0,
    /** Cost of a bare one-kana node that keeps the lattice connected (tuning knob). */
    val unkNodeCost: Int = 12000,
    /** How much the language model counts against the dictionary costs when ranking sentences. */
    val lmWeight: Float = Converter.DEFAULT_LM_WEIGHT,
    val boostCap1: Int = 150,
    val boostCap2: Int = 500,
    /**
     * 0 = sentences always start fresh; 1 = the left word (when the LM knows it) is the first word's bigram context,
     * and the user's pair (left word, first word) counts as the pairs inside a sentence do; 2 = as 1, but the n-gram
     * cost is the better of the two starts. Off: the context applies to about half the commits of the author's log
     * (12/04 / 12/07 dev 55 / 44%), but zenz already reads the text before the composition, so the conversions did
     * not get better (one 95.3 / 94.3 → 95.3 / 94.3, top1 87.4 / 86.1 → 87.4 / 85.9 with 2 and without the pairs; zenz
     * off: one ±0.2, top1 ±0.5 in every mode).
     */
    val leftContext: Int = 0,
    /** The user's pair (left word, first word) counts ([leftContext] 1 and 2). */
    val leftPairs: Boolean = true,
    /** The n-gram reads a sentence after the left word at all (else only [leftPairs]). */
    val leftLm: Boolean = true,
    /** Paths taken from the lattice, and how many of them (best by the LM) are kept for zenz. */
    // search wider than what zenz scores: the cheapest path can hide from the 8-path A* behind its
    // Viterbi heuristic (真空|ライン vs 真空|ら|院), and the extra paths only cost trigram lookups
    // 24 (from the GLM loop of 11/29): full log ksr +0.4 / +0.5, one +0.1 / +0.2 (dev / test)
    val nbestSearch: Int = 24,
    val nbestKeep: Int = Converter.NBEST,
    /** Add zenz's greedy generation to the candidates it scores (tuning knobs). */
    val zenzGenerate: Boolean = false,
    val zenzGenPenalty: Int = -2000,
    /**
     * The whole-reading word buckets (dictionary words, English, symbols, single kanji) follow zenz's order: the
     * order of the one-word sentences it scored with the others, then the words it did not score, as before.
     * 0 = off (dictionary order); 1 = zenz's NLL alone for words added to the batch ([zenzAllWords]), 2 = their own
     * n-gram cost counts too ([zenzRerank]'s formula), 3 = the best sentence's cost stands in for theirs.
     * Overnight loop of 12/09 (DeepSeek), re-measured on both logs (12/04, 12/08), dev and test, zenz on: with no
     * word added to the batch ([zenzAllWords] 0, [zenzAllRank] 0) the answer is visible in the bar in 4 more rows
     * (one +0.1 / +0.2 / +0.1 / 0 pt), first places do not move and zenz scores the same batch as before.
     */
    val zenzAll: Int = 1,
    /**
     * How many whole-reading words the N-best lacks join the zenz batch (they take the re-conversions' room; at most
     * 15 in all). 0 (default): none. 8 (DeepSeek's pick, with [zenzAllRank] 1 and [zenzAllKata]) gains on 12/08
     * dev, the split it was tuned on (top1 86.3 -> 86.6%), but loses first places on the other three splits
     * (12/04 dev 87.4 -> 86.9, 12/04 test 86.6 -> 86.3, 12/08 test 83.9 -> 83.4%; 18 first places lost, 11 won);
     * with [zenzAllRank] 0 it still costs 3 first places, as fewer re-conversions get scored.
     */
    val zenzAllWords: Int = 0,
    /** 1 = a word whose zenz total beats the best sentence's joins the sentence ranking (it can come first). */
    val zenzAllRank: Int = 0,
    /** Also score the reading written in katakana as a word, when words join the batch ([zenzAllWords] > 0). */
    val zenzAllKata: Boolean = true,
    /**
     * The reading in katakana takes the first place when the best sentence looks broken ([looksBroken]: an unknown
     * katakana word the n-gram cut into kana and kanji) and zenz scores the katakana at least [zenzKataGap] nats
     * better. zenz scores it alone, only then, so every other reading is ranked as before.
     * Both logs (12/04, 12/08), dev and test, zenz on: the check fires for 7 of 3218 conversions; with
     * [zenzKataCost] 0 the katakana answer comes first in 4 more rows (12/08 dev 2, 12/08 test 2), no first place
     * is lost, AJIMEE / casual / prediction the same, no speed change; with 1, 2 more rows. The shapes were drawn
     * from those very rows (the misses of DeepSeek's [zenzAllWords] run), so new logs have to confirm them.
     */
    val zenzKataFirst: Boolean = true,
    val zenzKataGap: Float = 0f,
    /**
     * The n-gram cost the katakana counts with: 0 (default) = none (the broken sentence's high cost counts against
     * it), 1 = the best sentence's (only zenz decides).
     */
    val zenzKataCost: Int = 0,
    /** Weight of the n-gram score (per 1000) against zenz's log-likelihood (nats). */
    val zenzWeight: Float = 0.15f,
    /** zenz judges slip repairs ([slipRepair]): the repair is scored with the reading as it was meant. */
    val zenzSlipFixes: Boolean = true,
    /** How much more natural (n-gram) a repair must read to be shown to zenz at all (looser than [slipPenalty]). */
    val zenzSlipGate: Int = 0,
    /**
     * A repair is offered (second place) when its zenz total is at least this much below the best sentence's (nats),
     * and takes the first place when it is [zenzSlipFirst] below. Author's log, dev (12/04 / 12/07), with the narrow
     * repairs as the fallback: the conversion of a slipped reading is in the top two for 48.6 / 50.2% (forgotten mark),
     * 40.2 / 40.9% (neighbouring key), 60.7 / 61.6% (ま / わ ⇄ ゛), first for 14.5 / 15.7, 10.1 / 14.7, 33.3 / 33.4%;
     * a wrong repair is in the bar for 2.4 / 3.0% of correctly typed readings, first for 0.3 / 0.0%. Offered at 0
     * instead: about 5 pt more in the top two, but a wrong repair for about 7-8% (docs/HANDOFF.md 1.39).
     */
    val zenzSlipShow: Float = -1f,
    val zenzSlipFirst: Float = 3f,
    /**
     * How many repairs (distinct conversions, best n-gram first) zenz scores; it offers the one it finds most natural
     * (the n-gram's best is often not the one meant: ひほん → 資本 before 日本). 3 instead of 1, dev 12/04 / 12/07: in the
     * top two 48.4 / 50.2 → 51.9 / 51.7% (forgotten mark), 40.2 / 40.9 → 44.6 / 45.2% (neighbouring key), 60.7 / 61.6 →
     * 61.6 / 61.3% (ま / わ ⇄ ゛); a wrong repair for 2.4 / 3.0 → 2.7 / 3.0% of correctly typed readings. 4 with
     * [flickSlipPenalty] on: about 0.5 pt more of each kind in the top two, but zenz's ranking (which waits for the
     * repairs' verdict) takes 8-12% longer than with 1 (AJIMEE / casual), 3 only 2-3%.
     */
    val zenzSlipCandidates: Int = 3,
    /**
     * Re-conversion (Gboard-style): each of [sens] with one word, or two neighbouring words taken together, swapped
     * for another word of the same piece of the reading (先生の講演 → 先生の公演, 小|銭入れ → 小銭入れ). The words
     * come from the dictionary and the user's own words, the user's picks first; only words the language model has
     * seen or the user has written (to the LM every unseen word costs the same, which makes rare entries look as
     * good as common ones). Scored as the sentence it came from plus the LM's change, minus the user's liking of the
     * new word; best first. Pieces of one kana (particles) are left alone.
     */
    val reconvertFrom: Int = 2,
    val reconvertPerWord: Int = 4,
    val reconvertTake: Int = 4,
    /** How many re-conversions zenz scores along with the N-best (at most [ZENZ_MAX_CANDIDATES] in all). */
    val reconvertZenz: Int = 4,
    /** How much more natural (lattice + LM cost) the repaired reading must be before it is offered. */
    // synthetic slips from the author's log (11/23-28): 79.8% repaired into the top two, and a repair shown
    // in the top three for 0.2% of correctly typed readings; one / ksr unchanged
    val slipPenalty: Int = 2000,
    /** ゛ ⇄ わ slips as well as ゛ ⇄ ま (わ sits right of the ゛゜小 key). */
    val waSlipFixes: Boolean = true,
    /**
     * Without zenz's verdict only the narrow repairs (a forgotten ゛ / ゜ / 小, ま ⇄ ゛) are offered: from the n-gram
     * score alone the wide ones (a neighbouring key, わ ⇄ ゛) put a wrong repair in the bar far too often (12/04 dev:
     * noise 1.5 → 9.5%). With zenz loaded, its verdict replaces this as soon as it has ranked the reading.
     */
    val ngramWideSlips: Boolean = false,
    /** Repairs ゛ / ゜ / 小 the user forgot anywhere in the reading (ひきたせたら → 引き出せたら, いかりて → 怒りで). */
    val forgotMarkFixes: Boolean = true,
    /** What each word with a mark put back costs on top of its dictionary cost. */
    val forgotPenalty: Int = 300,
    /** Repairs a kana that landed on the key above / below / left / right with the flick meant ([KeySlips]: ひほん → 日本). */
    val keySlipFixes: Boolean = true,
    /** What each word with a neighbouring key's kana put back costs on top of its dictionary cost. */
    val keySlipPenalty: Int = 1000,
    /** The same for the kana of a diagonal key (negative: not tried; 8 of the 96 one-kana slips of the 12/07 log). */
    val diagSlipPenalty: Int = -1,
    /**
     * The same for another flick of the same key (きょう for きょお; negative: not tried; 23 of the 96 one-kana slips of
     * the 12/07 log, after 47 on a neighbouring key). Only zenz's verdict offers these ([ngramWideSlips]). At 2000 (4
     * repairs) instead of off (zenz, dev 12/04 / 12/07): such slips in the top two 0 → 37.1 / 38.3%; forgotten mark
     * 51.9 / 51.7 → 51.9 / 50.7, neighbouring key 44.6 / 45.2 → 43.6 / 43.1, ま / わ ⇄ ゛ 61.6 / 61.3 → 61.4 / 61.3%;
     * a wrong repair in the bar for 2.7 / 3.0 → 3.2 / 3.3% of correctly typed readings (first 0.3 / 0.0%, the same).
     * At 1000 the other kinds lose more to its repairs (forgotten mark 49.3 / 49.9, neighbouring key 42.1 / 41.1%).
     */
    val flickSlipPenalty: Int = 2000,
    /** A 「」 typed for a kana of a key next to や's, or for や / ゆ / よ, is repaired too (だ」が → 誰が). */
    val bracketSlipFixes: Boolean = true,
    /**
     * How much worse zenz must score a previously picked candidate than the leading sentence before
     * [reorder] stops jumping it to the front (0 = off).
     */
    val reorderZenzGap: Float = 3.0f,
    /**
     * The same for readings of one or two kana, which are typed for many different words: a pick of the kana or of
     * a kanji there that zenz finds clearly worse in this context than the first stays behind it (12/08 dev top1
     * 86.1 -> 86.3%, 12/04 and both tests the same; 0.5 / 0.0 the same as 1.0, 2.0 no change).
     */
    val reorderZenzGapShort: Float = 1.0f,
    /**
     * How far the best conversion must trail the plain kana (when the kana is the best sentence) in the
     * word model's cost, and by how much zenz must also disfavor it (its total score), before the kana
     * keeps the first slot. Below either margin the conversion keeps it, as before.
     */
    val kanaFirstCostGap: Int = 3000,
    val kanaFirstZenzGap: Float = 4.0f,
    /**
     * Readings shorter than this need two picks before a picked candidate jumps ahead of the first. Off (1): at 3
     * it fixed one 12/08 dev case that [reorderZenzGapShort] fixes too and lost another (2 the same as off).
     */
    val historyJumpMinLen: Int = 1,
    /** Words offered right after a commit, before anything is typed (zero query, Mozc's next-word prediction). */
    val nextWordPredictions: Boolean = true,
    /** Learn what comes after a word ([UserHistory.learnNext]). */
    val nextWordLearning: Boolean = true,
    /** Also learn the next words inside one composition (a sentence's words), not only from one composition to the next. */
    val nextWordWithin: Boolean = true,
    val nextWordLimit: Int = 6,
    /** How often a word must have come next before it is offered. */
    val nextWordMinCount: Int = 1,
    /**
     * Which next words are not offered: 0 = none left out, 1 = particles / auxiliaries and other words the
     * dictionary does not predict (by part of speech; the author turned particle endings off), 2 = also plain
     * kana of 1–2 characters. PredEval dev ksr (12/04 / 12/07 logs): off 7.0 / 12.0%, 0: 7.9 / 13.7%,
     * 1: 7.6 / 12.8%, 2: 7.6 / 12.7%; learning only from one composition to the next: 7.3 / 12.3%;
     * at least 2 sightings: 7.3 / 12.4%. With the bar narrowed by its buttons (244 dp), 0: 7.7 / 13.7%,
     * 1: 7.5 / 12.8%. 0 from 1.38 at the author's request (the app's setting can switch back to 1).
     */
    val nextWordFilter: Int = 0,
    /** Complete the word still being typed at the end of a longer reading (きょうはさぶえ → 今日はサブエージェント). */
    val tailPredictions: Boolean = true,
    val tailMin: Int = 2,
    val tailMax: Int = 6,
    val tailTake: Int = 2,
    val tailOwnOnly: Boolean = false,
    /**
     * Where the completion of the last word is offered: 0 = with the other predictions (and on its own at
     * TAIL_FIRST), 1 = after the exact words, 2 = after the kana.
     */
    val tailPos: Int = 0,
    /** The first word of the best split is offered on its own (for a partial commit) from this many words on. */
    val firstWordMinWords: Int = 3,
    /**
     * Partial commits (12/08 review, experiment 1): how many cuts of the lead after its 2nd, 3rd, ... word follow the
     * first-word slots ([Candidate.Source.LEAD_PREFIX]; 0 = none), longest first ([prefixOrder] 0) or shortest first
     * (1); and whether the lead cut right before its first unsure word follows the first candidates.
     * Measured off (1.45): 1 slot gains one partial commit on 12/08 dev (21.6 -> 24.3%) but costs 0.2-0.4 pt of
     * answers visible in the bar on both dev splits; the unsure cut loses a partial commit on 12/04.
     */
    val prefixTake: Int = 0,
    val prefixOrder: Int = 0,
    val prefixBeforeUnsure: Boolean = false,
    /** How many first words of the next best sentences follow it (when they start with another word). */
    val altFirstWords: Int = 1,
    /**
     * A runner-up sentence this close to the best one comes before the first words: zenz's score (nats), or the
     * n-gram score when zenz has not ranked the reading.
     */
    val runnerUpGapZenz: Float = 2.0f,
    val runnerUpGapNgram: Int = 800,
    /**
     * How close (zenz total, or n-gram cost when zenz has not ranked the reading) another sentence has to come for
     * the first conversion to count as unsure where the two differ ([unsureSpans]).
     */
    val unsureGapZenz: Float = 1.0f,
    val unsureGapNgram: Int = 300,
    /** At most this many rivals are compared (the closest ones). */
    val unsureRivals: Int = 2,
    val predictionsFirst: Boolean = true,
    val altSkip: Boolean = true,
    /**
     * How many characters of alternative sentences with the lead sentence's split are worth prime bar places
     * (one same-split alternative is always kept; the rest wait at the end). A different split may be what
     * the user meant, so those are not counted.
     */
    val singleSegmentCharBudget: Int = 10,
    val slipFixes: Boolean = true,
    // particle / auxiliary endings (聞いた → 聞いたけど): off at the author's request
    val phrasePredictions: Boolean = false,
    // ？ / ！ endings: off — on the author's full log (11/23–28) they cost ksr 0.1 / 0.3 pt (dev / test)
    val punctPredictions: Boolean = false,
    /**
     * Where the joined sentence goes in [liveSplit]'s bar: after this many of the left half's candidates (0 = first,
     * the default 99 = after all of them, before the kana).
     * The live display and Enter take it from [LiveSplit.joined] wherever it is.
     * Partial commits scored in this bar (ConvEval `split=`; 12/04 dev / test, 12/08 dev / test, zenz on): first
     * 81.5 / 69.2 / 78.4 / 75.5%; after 1: 81.5 / 80.8 / 81.1 / 79.2%; after 2: 85.2 / 80.8 / 81.1 / 81.1%; after all
     * (99): 88.9 / 84.6 / 83.8 / 92.5% (17 more rows, none lost). The cost, the joined sentence leaving the bar for
     * whoever taps it rather than pressing Enter, is not in the old logs (1.45's `bar=split` will show it).
     */
    val splitJoinedAt: Int = JOINED_AFTER_LEFT,
    /**
     * Live Conversion: skip the zenz pass when the exact reading+surface has been committed this many
     * times (0 = off). A pick repeated this often is already the n-gram top, and zenz rarely overrides it.
     */
    val liveZenzSkipPicks: Int = 3,
    /**
     * The whole reading in kana and in katakana come no later than this place in the list (0-based; Int.MAX_VALUE =
     * where the slot plan puts them, at the end), from [kanaAtMinLen] kana on ([Converter.kanaForward]); not in the
     * left half's list of the ◀ bar (partial commits there lost a row each on 12/04 and 12/08 dev).
     * With live conversion ⏎ commits the conversion, so plain kana is a tap in the bar (ConvEval EVAL_KANA_BAR=1).
     * Logs, zenz on (12/04 dev / test, 12/08 dev / test, 12/09 test): plain-kana answers visible in the bar
     * 95.0 / 95.7 / 96.4 / 95.7 / 93.3% -> 98.2 / 95.7 / 98.0 / 97.7 / 97.8% at 4 (all in the first six), conversions
     * visible +0 / +0 / +2 / +1 / +0 rows, partial commits -1 row (12/08 test); first places unchanged. At 3: kana
     * 99.1 / 98.9 / 99.3 / 99.2 / 97.8%, but conversions -2 / -3 / 0 / -1 / 0 and partial commits -2 / 0 / -2 / -2 / 0
     * rows; at 5 kana visible less than at 4.
     */
    val kanaAt: Int = 4,
    val kanaAtMinLen: Int = 1,
    /**
     * Live conversion (⏎ commits the first candidate): when zenz ranks the plain kana first on a reading of
     * [kanaFirstLongMinLen] kana or more and the best conversion is at least [kanaFirstLongZenzGap] behind it in zenz's
     * score, the kana keeps the first place and the conversion comes second (before the typing predictions). The app
     * sets it from its setting (off / on / alternating by day, for an A/B on the phone's own log).
     * Logs, zenz on (12/04 dev, 12/08 dev / test, 12/09 test), first places of plain-kana answers / of conversions in
     * rows: gap 0 +53 / -61, 1 +49 / -50, 2 +45 / -35, 3 +32 / -19 (12/08 test and 12/09, live conversion: +12 / -3);
     * nothing else moves (the conversion stays second).
     */
    val kanaFirstLong: Boolean = false,
    val kanaFirstLongMinLen: Int = 3,
    val kanaFirstLongZenzGap: Float = 3f,
    /** さん alone or with a particle: a sentence starting with the digit 3 does not lead ([Converter.candidates]). */
    val sanNotThree: Boolean = true,
    /**
     * A prediction picked this many times or more (0 = off) for words starting with what is typed, at least
     * [repeatPredShare] of those picks and saving [repeatPredSaved] kana or more, comes right after the runner-up
     * sentence ([Converter.repeatedPrediction]), from [repeatPredMinLen] kana on. Never first.
     */
    val repeatPredPicks: Int = 2,
    val repeatPredShare: Float = 0.6f,
    val repeatPredSaved: Int = 2,
    val repeatPredMinLen: Int = 2,
    /**
     * A whole sentence of two words or more (10 kana at most) teaches conversions this weight ([UserHistory.learnWhole];
     * 0 = not learned), also when it ends in a particle / auxiliary / mark ([sentenceWholeParticleEnd]). Logs (zenz on,
     * 12/04 dev / test, 12/08 dev / test, 12/09 test): weight 1 and no particle endings lost 9 first places (8 net),
     * particle endings at weight 2 left out 8, weight 1 with them 2 (HANDOFF 1.55); as before 1.55.
     */
    val sentenceWholeWeight: Int = 2,
    val sentenceWholeParticleEnd: Boolean = true,
    /**
     * A whole sentence gains prediction evidence from its [predWholeMin]-th commit (0 = never), [predWholeWeight] per
     * commit (2 = a pick, as before 1.55; 1 = a word seen inside a sentence: after one commit it is offered from the
     * third kana in the two slots for those, after two like a pick), one ending in a particle / auxiliary / mark only
     * if [predWholeParticleEnd] ([CommitLearning.endsInFunctionWord]). Logs (12/04 dev / test, 12/08 dev / test,
     * 12/09 test): one-off sentences shown 2725 -> 569 times and tapped 4.0 -> 8.6% of them, prediction taps
     * 1349 -> 1365; gate 2 at weight 2 tapped 1334, weight 2 at once 1355 with one-offs tapped 4.0% (HANDOFF 1.55).
     */
    val predWholeMin: Int = 1,
    val predWholeWeight: Int = 1,
    val predWholeParticleEnd: Boolean = false,
    /**
     * A phrase ending in a one-kana particle that no dictionary lists ([HistoryCleanup.particlePhrase]: 私は, 猫が) gains
     * prediction evidence when committed as one word or as a sentence's segment (before 1.55 it did).
     */
    val predParticlePhrases: Boolean = false,
    /** Completions count conversion pass penalties too (before 1.55: a passed-over word could drop out of them). */
    val predWithPass: Boolean = false,
    /** From the third kana, up to two words seen only inside sentences (prediction weight 1) are offered. */
    val predSentenceWords: Boolean = true,
    /** A prediction tap clears the word's pass penalty in conversions (before 1.55 it did). */
    val predTapCancelsPass: Boolean = false,
    /** Learned conversions moving forward in the bar push the predictions among them down too (as before 1.55). */
    val reorderPredictions: Boolean = true,
    /**
     * A dictionary word in capitals that en.tsv writes with small letters too: en.tsv's spelling takes its place and the
     * capitals follow it (CHROME -> Chrome, CHROME). Logs (zenz on, 12/04 / 12/08 / 12/09): replacing the capitals
     * outright lost a partial commit written in capitals (12/08 test), and also moving capitals after an all-lowercase
     * en.tsv word (NEWS after news) lost 2 first places (12/04 dev, 12/08 dev); neither is done.
     */
    val capsToEnglish: Boolean = true,
) {
    companion object {
        /** [splitJoinedAt]: the joined sentence after all of the left half's candidates (1.47). */
        const val JOINED_AFTER_LEFT = Int.MAX_VALUE

        /**
         * The defaults with the eval harness's `EVAL_*` overrides ([env]: the process environment). Only the
         * evaluators (tools/predeval) and host tests call this.
         */
        fun fromEnv(env: (String) -> String? = System::getenv): ConverterConfig {
            val d = ConverterConfig()
            return ConverterConfig(
                numbers = d.numbers,
                numberCost = env("EVAL_NUMBER_COST")?.toInt() ?: 4000,
                numberCostPerChar = d.numberCostPerChar,
                unkNodeCost = env("EVAL_UNK_NODE")?.toInt() ?: d.unkNodeCost,
                lmWeight = env("EVAL_LMW")?.toFloat() ?: d.lmWeight,
                boostCap1 = env("EVAL_CAP1")?.toInt() ?: d.boostCap1,
                boostCap2 = env("EVAL_CAP2")?.toInt() ?: d.boostCap2,
                leftContext = env("EVAL_LEFT_CONTEXT")?.toInt() ?: 0,
                leftPairs = (env("EVAL_LEFT_PAIRS") ?: "1") == "1",
                leftLm = (env("EVAL_LEFT_LM") ?: "1") == "1",
                nbestSearch = d.nbestSearch,
                nbestKeep = d.nbestKeep,
                zenzGenerate = d.zenzGenerate,
                zenzGenPenalty = d.zenzGenPenalty,
                zenzAll = env("EVAL_ZENZ_ALL")?.toInt() ?: 1,
                zenzAllWords = env("EVAL_ZENZ_ALL_K")?.toInt() ?: 0,
                zenzAllRank = env("EVAL_ZENZ_ALL_RANK")?.toInt() ?: 0,
                zenzAllKata = (env("EVAL_ZENZ_ALL_KATA") ?: "1") != "0",
                zenzKataFirst = (env("EVAL_ZENZ_KATA_FIRST") ?: "1") != "0",
                zenzKataGap = env("EVAL_ZENZ_KATA_GAP")?.toFloat() ?: 0f,
                zenzKataCost = env("EVAL_ZENZ_KATA_COST")?.toInt() ?: 0,
                zenzWeight = d.zenzWeight,
                zenzSlipFixes = (env("EVAL_ZENZ_SLIPS") ?: "1") == "1",
                zenzSlipGate = env("EVAL_ZENZ_SLIP_GATE")?.toInt() ?: 0,
                zenzSlipShow = env("EVAL_ZENZ_SLIP_SHOW")?.toFloat() ?: -1f,
                zenzSlipFirst = env("EVAL_ZENZ_SLIP_FIRST")?.toFloat() ?: 3f,
                zenzSlipCandidates = env("EVAL_ZENZ_SLIP_K")?.toInt() ?: 3,
                reconvertFrom = d.reconvertFrom,
                reconvertPerWord = d.reconvertPerWord,
                reconvertTake = d.reconvertTake,
                reconvertZenz = d.reconvertZenz,
                slipPenalty = d.slipPenalty,
                waSlipFixes = (env("EVAL_WA_SLIPS") ?: "1") == "1",
                ngramWideSlips = (env("EVAL_NGRAM_WIDE") ?: "0") == "1",
                forgotMarkFixes = d.forgotMarkFixes,
                forgotPenalty = d.forgotPenalty,
                keySlipFixes = (env("EVAL_KEY_SLIPS") ?: "1") == "1",
                keySlipPenalty = env("EVAL_KEY_SLIP_PENALTY")?.toInt() ?: 1000,
                diagSlipPenalty = env("EVAL_DIAG_SLIP_PENALTY")?.toInt() ?: -1,
                flickSlipPenalty = env("EVAL_FLICK_SLIP_PENALTY")?.toInt() ?: 2000,
                bracketSlipFixes = (env("EVAL_BRACKET_SLIPS") ?: "1") == "1",
                reorderZenzGap = d.reorderZenzGap,
                reorderZenzGapShort = env("EVAL_REORDER_ZGAP_SHORT")?.toFloat() ?: 1.0f,
                kanaFirstCostGap = d.kanaFirstCostGap,
                kanaFirstZenzGap = d.kanaFirstZenzGap,
                historyJumpMinLen = env("EVAL_HIST_MINLEN")?.toInt() ?: 1,
                nextWordPredictions = (env("EVAL_ZQ") ?: "1") == "1",
                nextWordLearning = (env("EVAL_ZQ_LEARN") ?: "1") == "1",
                nextWordWithin = (env("EVAL_ZQ_WITHIN") ?: "1") == "1",
                nextWordLimit = env("EVAL_ZQ_LIMIT")?.toInt() ?: 6,
                nextWordMinCount = env("EVAL_ZQ_MIN")?.toInt() ?: 1,
                nextWordFilter = env("EVAL_ZQ_FILTER")?.toInt() ?: 0,
                tailPredictions = (env("EVAL_TAIL") ?: "1") == "1",
                tailMin = env("EVAL_TAIL_MIN")?.toInt() ?: 2,
                tailMax = env("EVAL_TAIL_MAX")?.toInt() ?: 6,
                tailTake = env("EVAL_TAIL_TAKE")?.toInt() ?: 2,
                tailOwnOnly = env("EVAL_TAIL_OWN") == "1",
                tailPos = env("EVAL_TAIL_POS")?.toInt() ?: 0,
                firstWordMinWords = d.firstWordMinWords,
                prefixTake = env("EVAL_PREFIX_TAKE")?.toInt() ?: 0,
                prefixOrder = env("EVAL_PREFIX_ORDER")?.toInt() ?: 0,
                prefixBeforeUnsure = env("EVAL_PREFIX_UNSURE") == "1",
                altFirstWords = d.altFirstWords,
                runnerUpGapZenz = d.runnerUpGapZenz,
                runnerUpGapNgram = d.runnerUpGapNgram,
                unsureGapZenz = env("EVAL_UNSURE_GAP")?.toFloat() ?: 1.0f,
                unsureGapNgram = env("EVAL_UNSURE_GAP_NGRAM")?.toInt() ?: 300,
                unsureRivals = d.unsureRivals,
                predictionsFirst = env("EVAL_PFIRST")?.let { it == "1" } ?: d.predictionsFirst,
                altSkip = d.altSkip,
                singleSegmentCharBudget = d.singleSegmentCharBudget,
                slipFixes = d.slipFixes,
                phrasePredictions = env("EVAL_PHRASE")?.let { it == "1" } ?: d.phrasePredictions,
                punctPredictions = env("EVAL_PUNCT")?.let { it == "1" } ?: d.punctPredictions,
                splitJoinedAt = env("EVAL_SPLIT_JOINED_AT")?.toInt() ?: JOINED_AFTER_LEFT,
                liveZenzSkipPicks = d.liveZenzSkipPicks,
                kanaAt = env("EVAL_KANA_AT")?.toInt() ?: d.kanaAt,
                kanaAtMinLen = env("EVAL_KANA_MIN_LEN")?.toInt() ?: d.kanaAtMinLen,
                kanaFirstLong = env("EVAL_KANA_FIRST_LONG")?.let { it == "1" } ?: d.kanaFirstLong,
                kanaFirstLongMinLen = env("EVAL_KANA_FIRST_LONG_MIN")?.toInt() ?: d.kanaFirstLongMinLen,
                kanaFirstLongZenzGap = env("EVAL_KANA_FIRST_LONG_GAP")?.toFloat() ?: d.kanaFirstLongZenzGap,
                sanNotThree = env("EVAL_SAN")?.let { it == "1" } ?: d.sanNotThree,
                repeatPredPicks = env("EVAL_REPEAT_PRED")?.toInt() ?: d.repeatPredPicks,
                repeatPredShare = env("EVAL_REPEAT_PRED_SHARE")?.toFloat() ?: d.repeatPredShare,
                repeatPredSaved = env("EVAL_REPEAT_PRED_SAVED")?.toInt() ?: d.repeatPredSaved,
                repeatPredMinLen = env("EVAL_REPEAT_PRED_MIN_LEN")?.toInt() ?: d.repeatPredMinLen,
                sentenceWholeWeight = env("EVAL_SENT_WHOLE_W")?.toInt() ?: d.sentenceWholeWeight,
                sentenceWholeParticleEnd = env("EVAL_SENT_WHOLE_PARTICLE")?.let { it == "1" } ?: d.sentenceWholeParticleEnd,
                predWholeMin = env("EVAL_PRED_WHOLE_MIN")?.toInt() ?: d.predWholeMin,
                predWholeWeight = env("EVAL_PRED_WHOLE_W")?.toInt() ?: d.predWholeWeight,
                predWholeParticleEnd = env("EVAL_PRED_WHOLE_PARTICLE")?.let { it == "1" } ?: d.predWholeParticleEnd,
                predParticlePhrases = env("EVAL_PRED_PARTICLE_WORDS")?.let { it == "1" } ?: d.predParticlePhrases,
                predWithPass = env("EVAL_PRED_WITH_PASS")?.let { it == "1" } ?: d.predWithPass,
                predSentenceWords = env("EVAL_PRED_SENT_WORDS")?.let { it == "1" } ?: d.predSentenceWords,
                predTapCancelsPass = env("EVAL_PRED_TAP_CANCEL")?.let { it == "1" } ?: d.predTapCancelsPass,
                reorderPredictions = env("EVAL_REORDER_PRED")?.let { it == "1" } ?: d.reorderPredictions,
                capsToEnglish = env("EVAL_CAPS")?.let { it == "1" } ?: d.capsToEnglish,
            )
        }
    }
}
