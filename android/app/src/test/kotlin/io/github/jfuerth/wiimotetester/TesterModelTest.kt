package io.github.jfuerth.wiimotetester

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TesterModelTest {
    private var now = 0L
    private val model = TesterModel { now }

    private fun msg(json: String) = model.handle(JSONObject(json))

    private fun streamingWiiRemotePlus() {
        model.setLink(Link.OPEN)
        msg("""{"t":"hello","fw":"0.2.0"}""")
        msg("""{"t":"state","s":"streaming","scan":true,"local":"A0:B7:65:49:26:02"}""")
        msg(
            """{"t":"info","addr":"2C:10:C1:58:20:C6","name":"Nintendo RVL-CNT-01-TR","ready":true,
               "ext":true,"ext_id":"0100a4200405","ext_type":"motionplus","mp_present":true,
               "mp_active":true,"mp_id":"0100a4200005","mp_mode":4,"calib":[513,511,509,609,610,610]}""",
        )
    }

    @Test
    fun lineAssemblerFindsJsonAfterLogTextAndAcrossChunks() {
        val got = mutableListOf<JSONObject>()
        val a = LineAssembler { got += it }
        a.feed("I (123) bt: noise\n\u0000garbage{\"t\":\"hel".toByteArray())
        a.feed("lo\",\"fw\":\"0.2.0\"}\r\nnot json\n{\"t\":broken\n".toByteArray())
        assertEquals(1, got.size)
        assertEquals("0.2.0", got[0].getString("fw"))
    }

    @Test
    fun verdictReportsBuiltInMotionPlusThenWorkingAfterGyroTest() {
        streamingWiiRemotePlus()
        assertEquals(Tone.WARN, model.verdict().tone)
        assertTrue(model.verdict().text.contains("built in"))

        // 40 still samples to auto-zero, then spin each axis both ways in slow mode.
        repeat(40) { msg("""{"t":"in","b":0,"mp":[8192,8192,8192,7]}""") }
        assertNotNull(model.snapshot().gyroDps)
        val delta = 1800 // ≈ 131°/s in slow mode
        msg("""{"t":"in","b":0,"mp":[${8192 + delta},${8192 + delta},${8192 + delta},7]}""")
        msg("""{"t":"in","b":0,"mp":[${8192 - delta},${8192 - delta},${8192 - delta},0]}""")
        assertEquals(Tone.GOOD, model.verdict().tone)
    }

    @Test
    fun jsonNullFieldsBecomeEmptyStrings() {
        model.setLink(Link.OPEN)
        msg("""{"t":"state","s":"streaming","scan":true}""")
        msg("""{"t":"info","name":"Nintendo RVL-CNT-01","ready":true,"ext":false,"ext_id":null,"ext_type":null,"mp_id":null}""")
        val info = model.snapshot().info
        assertEquals("", info.extType)
        assertEquals("", info.extId)
        assertEquals("", info.mpId)
    }

    @Test
    fun claimedWiiRemotePlusWithoutMotionPlusIsFlagged() {
        model.setLink(Link.OPEN)
        msg("""{"t":"state","s":"streaming","scan":true}""")
        msg("""{"t":"info","name":"Nintendo RVL-CNT-01-TR","ready":true,"mp_present":false,"mp_active":false}""")
        assertEquals(Tone.BAD, model.verdict().tone)
    }

    @Test
    fun homeButtonAndAllButtonsCheck() {
        streamingWiiRemotePlus()
        msg("""{"t":"in","b":128}""")
        assertTrue(model.snapshot().seenButtons and 0x0080 != 0)
        assertFalse(model.checks()[0].ok)
        BUTTONS.forEach { (_, bit) -> msg("""{"t":"in","b":$bit}""") }
        assertTrue(model.checks()[0].ok)
    }

    @Test
    fun accelerometerUsesCalibration() {
        streamingWiiRemotePlus()
        msg("""{"t":"in","b":0,"a":[513,511,610]}""")
        val g = model.snapshot().accelG!!
        assertEquals(0f, g[0], 1e-3f)
        assertEquals(1.0f, g[2], 0.02f)
    }

    @Test
    fun remoteStateClearedWhenDongleGoesBackToScanning() {
        streamingWiiRemotePlus()
        msg("""{"t":"in","b":8,"ir":[[100,200]]}""")
        msg("""{"t":"state","s":"scanning","scan":true}""")
        val s = model.snapshot()
        assertFalse(s.connected)
        assertEquals("", s.info.name)
        assertEquals(0, s.seenButtons)
        assertTrue(s.ir.isEmpty())
    }

    @Test
    fun unpluggingDongleForgetsEverything() {
        streamingWiiRemotePlus()
        model.setLink(Link.NO_DONGLE, "Dongle unplugged")
        val s = model.snapshot()
        assertEquals("", s.fw)
        assertFalse(s.connected)
        assertNull(s.gyroRaw)
        assertTrue(s.verdict.text.startsWith("Plug"))
    }
}
