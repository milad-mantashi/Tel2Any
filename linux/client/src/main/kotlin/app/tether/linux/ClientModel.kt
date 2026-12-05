package app.tether.linux

import app.tether.core.AudioFrame
import app.tether.core.Message
import app.tether.core.T
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

data class SmsRow(
    val id: Long, val thread: Long, val address: String, val body: String,
    val date: Long, val box: Int, val read: Boolean, val sub: Int?
)

data class CallRow(
    val id: String, val number: String, val name: String?, val state: String,
    val direction: String, val held: Boolean, val since: Long?
)

data class RecentCallRow(val id: Long, val number: String, val name: String?, val date: Long, val duration: Int, val type: Int, val sub: Int?)
data class SimChoice(val sub: Int?, val label: String) { override fun toString() = label }
data class ContactRow(val id: Long, val name: String, val numbers: List<String>)

interface ClientLink {
    val connected: Boolean
    fun send(type: String, body: JSONObject = JSONObject(), expectReply: Boolean = false): Int
    fun sendAudio(frame: AudioFrame): Boolean
    fun pair(code: String)
    fun connect()
    fun close()
}

class ClientModel(val link: ClientLink) {
    val sms = ConcurrentHashMap<Long, SmsRow>()
    val calls = ConcurrentHashMap<String, CallRow>()
    val callHistory = ConcurrentHashMap<Long, RecentCallRow>()
    val contacts = ConcurrentHashMap<Long, ContactRow>()
    val sims = CopyOnWriteArrayList<SimChoice>()
    val listeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile var status = "Not connected"
        private set
    @Volatile var masterName = ""
        private set
    @Volatile var onIncomingCall: ((CallRow) -> Unit)? = null
    @Volatile var onIncomingSms: ((SmsRow) -> Unit)? = null
    @Volatile var onAudioStart: ((JSONObject) -> Unit)? = null
    @Volatile var onAudioStop: (() -> Unit)? = null
    @Volatile var onAudioUplink: ((Boolean) -> Unit)? = null

    fun connected() {
        status = "Connected — syncing phone data"
        val b = JSONObject()
            .put("sms", 0).put("calls", 0).put("contacts", "")
            .put("codecs", JSONArray().put("opus").put("pcmu"))
            .put("client", JSONObject().put("kind", "android").put("name", "Tether Linux"))
        link.send(T.SYNC, b)
        changed()
    }

    fun disconnected(reason: String) {
        status = "Disconnected: $reason"
        onAudioStop?.invoke()
        changed()
    }

    fun receive(m: Message) {
        when (m.t) {
            T.STATUS -> {
                masterName = m.b.optString("device", "")
                sims.clear()
                sims.add(SimChoice(null, "Default SIM"))
                m.b.optJSONArray("sims")?.let { array ->
                    for (i in 0 until array.length()) array.optJSONObject(i)?.let { sim ->
                        val sub = sim.optInt("sub", -1)
                        if (sub >= 0) {
                            val label = listOf(sim.optString("name"), sim.optString("carrier"))
                                .filter(String::isNotBlank).distinct().joinToString(" · ").ifBlank { "SIM ${sim.optInt("slot") + 1}" }
                            sims.add(SimChoice(sub, label))
                        }
                    }
                }
                status = buildString {
                    append(if (masterName.isBlank()) "Connected" else "Connected to $masterName")
                    val sims = m.b.optJSONArray("sims")
                    if (sims != null && sims.length() > 0) {
                        append(" · ")
                        append((0 until sims.length()).mapNotNull { i ->
                            sims.optJSONObject(i)?.optString("carrier")?.takeIf(String::isNotBlank)
                        }.joinToString(", "))
                    }
                }
            }
            T.SMS_BATCH -> m.b.optJSONArray("items")?.let { array ->
                for (i in 0 until array.length()) array.optJSONObject(i)?.let { putSms(it, false) }
            }
            T.SMS_NEW -> m.b.optJSONObject("item")?.let { putSms(it, true) }
            T.SMS_DELETED -> m.b.optJSONArray("ids")?.let { ids ->
                for (i in 0 until ids.length()) sms.remove(ids.optLong(i))
            }
            T.CALLS_BATCH -> m.b.optJSONArray("items")?.let { array ->
                for (i in 0 until array.length()) array.optJSONObject(i)?.let(::putCallHistory)
            }
            T.CALLS_DELETED -> m.b.optJSONArray("ids")?.let { ids ->
                for (i in 0 until ids.length()) callHistory.remove(ids.optLong(i))
            }
            T.CALL_STATE -> {
                m.b.optJSONObject("call")?.let(::putCall)
                    ?: if (m.b.has("cid")) putCall(m.b)
                    else Unit
            }
            T.CALL_LIST -> m.b.optJSONArray("items")?.let { array ->
                calls.clear()
                for (i in 0 until array.length()) array.optJSONObject(i)?.let(::putCall)
            }
            T.CONTACTS_BATCH -> m.b.optJSONArray("items")?.let { array ->
                for (i in 0 until array.length()) array.optJSONObject(i)?.let { o ->
                    val nums = o.optJSONArray("phones")?.let { p ->
                        (0 until p.length()).mapNotNull { p.optJSONObject(it)?.optString("n")?.takeIf(String::isNotBlank) }
                    }.orEmpty()
                    val id = o.optLong("id")
                    contacts[id] = ContactRow(id, o.optString("name"), nums)
                }
            }
            "audio.start" -> onAudioStart?.invoke(m.b)
            "audio.stop" -> onAudioStop?.invoke()
            "audio.uplink" -> onAudioUplink?.invoke(m.b.optBoolean("on", false))
            else -> Unit
        }
        changed()
    }

    fun dial(number: String, sub: Int? = null) {
        val n = number.trim()
        if (n.isBlank()) return
        link.send(T.CALL_DIAL, JSONObject().put("num", n).apply { sub?.let { put("sub", it) } }, true)
    }

    fun answer(call: CallRow) = link.send(T.CALL_ANSWER, JSONObject().put("cid", call.id))
    fun reject(call: CallRow) = link.send(T.CALL_REJECT, JSONObject().put("cid", call.id))
    fun end(call: CallRow) = link.send(T.CALL_END, JSONObject().put("cid", call.id))
    fun setHeld(call: CallRow, held: Boolean) = link.send(T.CALL_HOLD, JSONObject().put("cid", call.id).put("hold", held))

    fun sendSms(to: String, body: String, sub: Int? = null): Int =
        link.send(T.SMS_SEND, JSONObject().put("to", to.trim()).put("body", body.trim())
            .apply { sub?.let { put("sub", it) } }, true)

    fun markRead(thread: Long, upTo: Long) =
        link.send(T.SMS_READ, JSONObject().put("thread", thread).put("upTo", upTo))

    private fun putSms(o: JSONObject, notify: Boolean) {
        val row = SmsRow(
            o.optLong("id"), o.optLong("thread"), o.optString("addr"), o.optString("body"),
            o.optLong("date"), o.optInt("box"), o.optBoolean("read"), if (o.has("sub")) o.optInt("sub") else null
        )
        sms[row.id] = row
        if (notify && !row.read && row.box == 1) onIncomingSms?.invoke(row)
    }

    private fun putCallHistory(o: JSONObject) {
        val row = RecentCallRow(o.optLong("id"), o.optString("num"), o.optString("name").takeIf(String::isNotBlank),
            o.optLong("date"), o.optInt("dur"), o.optInt("type"), if (o.has("sub")) o.optInt("sub") else null)
        callHistory[row.id] = row
    }

    private fun putCall(o: JSONObject) {
        val row = CallRow(
            o.optString("cid"), o.optString("num"), o.optString("name").takeIf(String::isNotBlank),
            o.optString("state"), o.optString("dir"), o.optBoolean("hold"), if (o.has("since")) o.optLong("since") else null
        )
        if (row.state == "ended") calls.remove(row.id) else {
            val previous = calls.put(row.id, row)
            if (row.state == "ringing" && previous?.state != "ringing") onIncomingCall?.invoke(row)
        }
    }

    private fun changed() = listeners.forEach { runCatching(it) }
}
