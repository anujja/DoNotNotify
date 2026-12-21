package com.donotnotify.donotnotify

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SimpleNotificationChannelTest {

    private fun note(channelId: String? = null, channelName: String? = null) = SimpleNotification(
        appLabel = "A", packageName = "com.x", title = "t", text = "x", timestamp = 1,
        channelId = channelId, channelName = channelName
    )

    @Test
    fun `label prefers the channel name`() {
        assertEquals("Promotions", note("promo_v2", "Promotions").channelLabel())
    }

    @Test
    fun `label falls back to the id when the name is missing or blank`() {
        assertEquals("promo_v2", note("promo_v2", null).channelLabel())
        assertEquals("promo_v2", note("promo_v2", " ").channelLabel())
    }

    @Test
    fun `label is null when the channel is unknown`() {
        assertNull(note().channelLabel())
        assertNull(note("", "").channelLabel())
    }

    @Test
    fun `history saved before channels were recorded still loads`() {
        val old = """{"appLabel":"A","packageName":"com.x","title":"t","text":"x","timestamp":5,"wasOngoing":false,"id":"abc"}"""
        val loaded = Gson().fromJson(old, SimpleNotification::class.java)
        assertEquals("abc", loaded.id)
        assertNull(loaded.channelId)
        assertNull(loaded.channelLabel())
    }

    @Test
    fun `channel survives a save and load`() {
        val gson = Gson()
        val loaded = gson.fromJson(gson.toJson(note("promo_v2", "Promotions")), SimpleNotification::class.java)
        assertEquals("promo_v2", loaded.channelId)
        assertEquals("Promotions", loaded.channelName)
    }
}
