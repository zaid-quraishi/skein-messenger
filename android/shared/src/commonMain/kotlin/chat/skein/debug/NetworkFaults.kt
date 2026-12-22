package chat.skein.debug

object NetworkFaults {
    @Volatile
    private var dropInboundRemaining: Int = 0

    @Volatile
    private var failOutboundRemaining: Int = 0

    fun dropNextInbound(count: Int) {
        dropInboundRemaining = count
    }

    fun failNextOutbound(count: Int) {
        failOutboundRemaining = count
    }

    /** @return true if the caller must silently swallow the frame it just received. */
    fun consumeInboundDrop(): Boolean {
        if (dropInboundRemaining <= 0) return false
        dropInboundRemaining -= 1
        return true
    }

    /** @return true if the caller must fail the write it was about to make. */
    fun consumeOutboundFailure(): Boolean {
        if (failOutboundRemaining <= 0) return false
        failOutboundRemaining -= 1
        return true
    }
}

/** Thrown in place of a real socket write failure when `FAIL_OUT` is armed. */
class InjectedSocketFailure : Exception("debug fault injection: socket write failed")
