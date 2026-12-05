package app.tether.linux

import app.tether.core.AudioFrame
import app.tether.core.Message
import app.tether.core.T
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientModelTest {
    private class FakeLink : ClientLink {
        override var connected = true
        var lastType = ""
        var lastBody = JSONObject()
        override fun send(type: String, body: JSONObject, expectReply: Boolean): Int {
            lastType = type
            lastBody = body
            return if (expectReply) 42 else 0
        }
        override fun sendAudio(frame: AudioFrame) = true
        override fun pair(code: String) = Unit
        override fun connect() = Unit
        override fun close() = Unit
    }

    @Test fun sendingSmsUsesTheMasterSim() {
        val link = FakeLink()
        val model = ClientModel(link)
        model.sendSms("+15551234567", "Hello from Linux")
        assertEquals(T.SMS_SEND, link.lastType)
        assertEquals("+15551234567", link.lastBody.getString("to"))
        assertEquals("Hello from Linux", link.lastBody.getString("body"))
    }

    @Test fun incomingSmsIsStoredAndNotified() {
        val model = ClientModel(FakeLink())
        var notified: SmsRow? = null
        model.onIncomingSms = { notified = it }
        model.receive(Message(T.SMS_NEW, JSONObject().put("item", JSONObject()
            .put("id", 7).put("thread", 3).put("addr", "+15551234567")
            .put("body", "Incoming").put("date", 100L).put("box", 1).put("read", false))))
        assertEquals("Incoming", model.sms[7L]?.body)
        assertEquals("+15551234567", notified?.address)
    }

    @Test fun answeredOrRejectedCallsKeepThePhoneCallId() {
        val link = FakeLink()
        val model = ClientModel(link)
        model.receive(Message(T.CALL_STATE, JSONObject()
            .put("cid", "phone-call-1").put("num", "+15557654321")
            .put("state", "ringing").put("dir", "in").put("hold", false)))
        val call = model.calls["phone-call-1"]
        assertTrue(call != null)
        model.answer(call!!)
        assertEquals(T.CALL_ANSWER, link.lastType)
        assertEquals("phone-call-1", link.lastBody.getString("cid"))
        model.end(call)
        assertEquals(T.CALL_END, link.lastType)
        assertFalse(model.calls.isEmpty())
    }
}
