package com.ridechat.voice

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class RosterEntry(val id: String, val name: String, val isHost: Boolean, val online: Boolean)

/** The signalling messages. Each one is a JSON object on one line. */
internal sealed interface Message {
    data class Hello(val version: Int, val id: String, val name: String) : Message
    data class Roster(val riders: List<RosterEntry>) : Message
    data class Refused(val reason: Reason) : Message {
        enum class Reason { FULL, VERSION }
    }

    /**
     * WebRTC setup between two riders. [link] names one connection attempt, so that late messages from an
     * earlier attempt can be ignored. [text] is the SDP or the candidate.
     */
    data class Peer(
        val kind: Kind,
        val from: String,
        val to: String,
        val link: String,
        val text: String,
        val mid: String = "",
        val line: Int = 0,
    ) : Message {
        enum class Kind { OFFER, ANSWER, CANDIDATE }
    }

    /** A member leaves. */
    data object Bye : Message

    /** The host ends the ride. */
    data object End : Message
    data object Ping : Message

    companion object {
        const val VERSION = 1
        const val MAX_NAME = 32
        private val ID = Regex("[a-z0-9]{12}")

        fun encode(message: Message): String {
            val json = JSONObject()
            when (message) {
                is Hello -> json.put("type", "hello").put("version", message.version)
                    .put("id", message.id).put("name", message.name)
                is Roster -> json.put("type", "roster").put(
                    "riders",
                    JSONArray(
                        message.riders.map {
                            JSONObject().put("id", it.id).put("name", it.name)
                                .put("host", it.isHost).put("online", it.online)
                        },
                    ),
                )
                is Refused -> json.put("type", "refused").put("reason", message.reason.name)
                is Peer -> json.put("type", message.kind.name.lowercase()).put("from", message.from)
                    .put("to", message.to).put("link", message.link).put("text", message.text)
                    .put("mid", message.mid).put("line", message.line)
                Bye -> json.put("type", "bye")
                End -> json.put("type", "end")
                Ping -> json.put("type", "ping")
            }
            return json.toString()
        }

        /** Returns null for anything that is not a valid message. */
        fun decode(line: String): Message? = try {
            val json = JSONObject(line)
            when (val type = json.getString("type")) {
                "hello" -> Hello(json.getInt("version"), id(json, "id"), cleanName(json.getString("name")))
                "roster" -> {
                    val riders = json.getJSONArray("riders")
                    Roster(
                        List(riders.length()) {
                            val rider = riders.getJSONObject(it)
                            RosterEntry(
                                id(rider, "id"),
                                cleanName(rider.getString("name")),
                                rider.getBoolean("host"),
                                rider.getBoolean("online"),
                            )
                        },
                    )
                }
                "refused" -> Refused(Refused.Reason.valueOf(json.getString("reason")))
                "offer", "answer", "candidate" -> Peer(
                    Peer.Kind.valueOf(type.uppercase()),
                    id(json, "from"),
                    id(json, "to"),
                    id(json, "link"),
                    json.getString("text"),
                    json.getString("mid"),
                    json.getInt("line"),
                )
                "bye" -> Bye
                "end" -> End
                "ping" -> Ping
                else -> null
            }
        } catch (_: JSONException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        fun newId(): String = java.util.UUID.randomUUID().toString().replace("-", "").take(12)

        fun cleanName(name: String): String =
            name.filterNot { it.isISOControl() }.trim().take(MAX_NAME).ifEmpty { "Rider" }

        private fun id(json: JSONObject, key: String): String =
            json.getString(key).also { require(ID.matches(it)) { "bad id" } }
    }
}
