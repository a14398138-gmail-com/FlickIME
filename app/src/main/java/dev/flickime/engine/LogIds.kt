package dev.flickime.engine

/**
 * Ids that tie the log's lines together: every logged commit gets its own [next] id (unique on the device: the counter
 * starts from [last] and every new value goes to [save]), and the lines of one composition (its commits, its ⌫ runs,
 * the candidates removed from it) share [composition], so a partial commit, the rest of its reading and the retyping
 * before it can be read together.
 */
class LogIds(private var last: Long, private val save: (Long) -> Unit) {
    private var comp = 0L

    fun next(): Long {
        last++
        save(last)
        return last
    }

    /** The current composition's id: a new one the first time it is asked for after [endComposition]. */
    val composition: Long
        get() {
            if (comp == 0L) comp = next()
            return comp
        }

    /** The composition is over (committed whole, dropped or reset): the next line starts a new one. */
    fun endComposition() { comp = 0L }
}
