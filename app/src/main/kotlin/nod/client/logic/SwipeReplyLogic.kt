package nod.client.logic

/** How far a message moves under the finger when the owner swipes it. */
object SwipeReplyLogic {
    /** Past [trigger] the message moves at a fraction of the finger's speed, and never past [most]. */
    fun next(offset: Float, delta: Float, trigger: Float, most: Float): Float {
        val speed = if (offset >= trigger && delta > 0f) PAST_TRIGGER_SPEED else 1f
        return (offset + delta * speed).coerceIn(0f, most)
    }

    /** The same for a row that moves both ways, each only when there is something to do on that side. */
    fun nextBoth(offset: Float, delta: Float, trigger: Float, most: Float, right: Boolean, left: Boolean): Float {
        val away = (offset >= trigger && delta > 0f) || (offset <= -trigger && delta < 0f)
        return (offset + delta * if (away) PAST_TRIGGER_SPEED else 1f).coerceIn(if (left) -most else 0f, if (right) most else 0f)
    }

    fun armed(offset: Float, trigger: Float): Boolean = offset >= trigger

    /** How much of the reply sign shows, 0 to 1. */
    fun sign(offset: Float, trigger: Float): Float = if (trigger <= 0f) 0f else (offset / trigger).coerceIn(0f, 1f)

    private const val PAST_TRIGGER_SPEED = 0.35f
}
