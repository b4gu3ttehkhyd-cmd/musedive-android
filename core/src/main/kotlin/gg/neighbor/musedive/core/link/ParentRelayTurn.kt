// Copyright 2026 notef
// SPDX-License-Identifier: Apache-2.0

package gg.neighbor.musedive.core.link

import gg.neighbor.musedive.core.muse.MuseChatAck
import gg.neighbor.musedive.core.muse.MuseChatRow
import gg.neighbor.musedive.core.muse.MuseChatTurn
import gg.neighbor.musedive.core.muse.MuseHeader
import gg.neighbor.musedive.core.muse.MuseJson
import gg.neighbor.musedive.core.muse.MuseServiceFrame.Payload
import java.io.ByteArrayOutputStream
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * Sends a text-only parent-mode relay turn over the gadget's live [GadgetSession] using the proven
 * `/chat/subscribe` + `/chat/stream` endpoints (same wire contract as [VoiceTurn], without audio).
 * Stops early as soon as [isSatisfied] becomes true (e.g. when Tofu pushes the result via `phone.parent_sync`).
 */
class ParentRelayTurn(
    private val session: GadgetSession,
    private val onReply: (String) -> Unit = {},
    private val isSatisfied: () -> Boolean = { false },
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 },
    private val newRequestId: () -> String = { "musedive-parent-" + UUID.randomUUID() },
) {
    sealed class Outcome {
        data class Completed(val replies: List<String>, val satisfiedByPush: Boolean) : Outcome()
        data class Failed(val reason: String, val httpStatus: Int = 0) : Outcome()
    }

    private val turn = MuseChatTurn()
    private val pending = ByteArrayOutputStream()
    @Volatile private var subscribed = true
    @Volatile private var lastReplyAt: Long? = null

    private class Subscription(val id: Long, val status: CompletableDeferred<Int>)

    suspend fun run(chat: UUID, nodeId: String, message: String, timeoutMs: Long = REPLY_TIMEOUT_MS): Outcome {
        require(chat.version() == 4 && chat.variant() == 2)
        var subscription = subscribe(chat) ?: return Outcome.Failed("subscribe_open_failed")
        try {
            val status = withTimeoutOrNull(ACK_TIMEOUT_MS) { subscription.status.await() } ?: 0
            val fresh = status == 404
            if (!fresh && (!subscribed || status !in 200..299)) {
                return Outcome.Failed("subscribe_http_$status", status)
            }
            val body = textBody(chat, nodeId, message)
            val reply = session.request(
                method = "POST",
                path = "/chat/stream",
                body = body,
                headers = headers("application/json"),
                timeoutMs = ACK_TIMEOUT_MS,
            ) ?: return Outcome.Failed("no_answer")
            val ack = MuseChatAck.parse(reply.body, chat)
            if (reply.status !in 200..299 || ack == null) {
                return Outcome.Failed("refused_http_${reply.status}", reply.status)
            }
            if (fresh) {
                session.closeStream(subscription.id, "new parent relay chat")
                subscription = subscribe(chat) ?: return Outcome.Failed("subscribe_reopen_failed")
                val reopened = withTimeoutOrNull(ACK_TIMEOUT_MS) { subscription.status.await() } ?: 0
                if (reopened !in 200..299) return Outcome.Failed("subscribe_reopen_http_$reopened", reopened)
            }
            synchronized(this) {
                turn.acknowledged(ack).forEach(::deliverReply)
            }
            val began = nowMs()
            while (subscribed && !isSatisfied()) {
                delay(POLL_MS)
                val last = lastReplyAt
                if (last != null) {
                    if (nowMs() - last >= SETTLE_AFTER_REPLY_MS) break
                } else if (nowMs() - began >= timeoutMs) {
                    break
                }
            }
            val replies = synchronized(this) { turn.replies.toList() }
            return Outcome.Completed(replies, satisfiedByPush = isSatisfied())
        } finally {
            session.closeStream(subscription.id, "parent relay done")
        }
    }

    private suspend fun subscribe(chat: UUID): Subscription? {
        val status = CompletableDeferred<Int>()
        val data = """{"session_id":"$chat"}""".encodeToByteArray()
        subscribed = true
        val id = session.openStream("POST", "/chat/subscribe", data, headers("application/x-ndjson")) { frame ->
            synchronized(this) {
                when (val p = frame.payload) {
                    is Payload.Response -> {
                        if (p.response.status in 200..299) take(p.response.body, chat)
                        subscribed = p.response.status in 200..299 && !p.response.endBody
                        status.complete(p.response.status)
                    }
                    is Payload.Body -> {
                        if (subscribed) take(p.chunk.data, chat)
                        if (p.chunk.endBody) subscribed = false
                    }
                    is Payload.Reset -> {
                        subscribed = false
                        status.complete(0)
                    }
                    is Payload.Request, null -> Unit
                }
            }
        } ?: return null
        return Subscription(id, status)
    }

    private fun take(data: ByteArray, chat: UUID) {
        pending.write(data)
        var bytes = pending.toByteArray()
        var newline = bytes.indexOf('\n'.code.toByte())
        while (newline >= 0) {
            val line = bytes.copyOfRange(0, newline).decodeToString()
            bytes = bytes.copyOfRange(newline + 1, bytes.size)
            MuseChatRow.parse(line, chat)?.let { row -> turn.accept(row)?.let(::deliverReply) }
            newline = bytes.indexOf('\n'.code.toByte())
        }
        pending.reset()
        pending.write(bytes)
    }

    private fun deliverReply(text: String) {
        lastReplyAt = nowMs()
        onReply(text)
    }

    private fun headers(accept: String) = listOf(
        MuseHeader("x-request-id", newRequestId()),
        MuseHeader("x-app-id", "hatch-web"),
        MuseHeader("content-type", "application/json"),
        MuseHeader("accept", accept),
    )

    companion object {
        const val ACK_TIMEOUT_MS = 20_000L
        const val REPLY_TIMEOUT_MS = 35_000L
        const val SETTLE_AFTER_REPLY_MS = 2_000L
        const val POLL_MS = 150L

        /** Builds a text-only `/chat/stream` body using the same fields as [gg.neighbor.musedive.core.muse.MuseVoiceNote]. */
        fun textBody(chat: UUID, nodeId: String, message: String): ByteArray {
            val body = buildJsonObject {
                put("session_id", JsonPrimitive(chat.toString()))
                put("node_id", JsonPrimitive(nodeId))
                put("message", JsonPrimitive(message))
                put("output_modality", JsonPrimitive("text"))
                put("device", JsonPrimitive("mcu-wearable"))
                put("items", JsonArray(emptyList()))
            }
            return MuseJson.sorted(body).encodeToByteArray()
        }
    }
}
