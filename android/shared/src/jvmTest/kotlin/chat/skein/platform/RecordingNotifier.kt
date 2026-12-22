package chat.skein.platform

import java.util.concurrent.ConcurrentLinkedQueue

class RecordingNotifier : Notifier {
    val posted = ConcurrentLinkedQueue<String>()
    val cleared = ConcurrentLinkedQueue<String>()

    /** One entry per call to the notifier's clear, with the ids it carried. */
    val clearCalls = ConcurrentLinkedQueue<List<String>>()

    override suspend fun postFor(conversationId: String) {
        posted += conversationId
    }

    override suspend fun clear(conversationIds: Collection<String>) {
        cleared += conversationIds
        clearCalls += conversationIds.toList()
    }

    override fun clearAll() = Unit

    override fun enterConversation(conversationId: String): Any = Unit

    override fun leaveConversation(token: Any) = Unit
}
