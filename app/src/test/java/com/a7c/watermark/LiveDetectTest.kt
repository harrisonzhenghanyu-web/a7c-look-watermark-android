package com.a7c.watermark

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveDetectTest {
    @Test
    fun liveNamesInDcimFolder() {
        assertTrue(LivePhoto.isLiveName("LV00010.JPG"))
        assertTrue(LivePhoto.isLiveName("lv00010.jpg"))
        assertFalse(LivePhoto.isLiveName("DSC00010.JPG"))
        assertFalse(LivePhoto.isLiveName("LV0001.JPG"))
        assertFalse(LivePhoto.isLiveName("LV00010.MP4"))
        assertFalse(LivePhoto.isLiveName(null))
    }

    @Test
    fun legacyFoldersStillDetected() {
        assertTrue(LivePhoto.isLiveDir("LIVPHOTO"))
        assertTrue(LivePhoto.isLiveDir("LIVEPHOTO"))
        assertFalse(LivePhoto.isLiveDir("100MSDCF"))
    }

    @Test
    fun headWithMicroVideoXmpLooksLive() {
        val xmp = "http://ns.adobe.com/xap/1.0/\u0000<x:xmpmeta><rdf:Description GCamera:MicroVideo=\"1\" GCamera:MicroVideoOffset=\"79708255\"/></x:xmpmeta>"
        assertTrue(LivePhoto.headLooksLive(xmp.toByteArray(Charsets.US_ASCII)))
        val motion = "<rdf:Description GCamera:MotionPhoto=\"1\"/>".toByteArray(Charsets.US_ASCII)
        assertTrue(LivePhoto.headLooksLive(motion))
        val plain = ("\u00FF\u00D8\u00FF\u00E0 JFIF" + "x".repeat(200)).toByteArray(Charsets.ISO_8859_1)
        assertFalse(LivePhoto.headLooksLive(plain))
    }
}
