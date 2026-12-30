package com.tvware.launcher.remote

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class RemoteStreamProtocolTest {

    @Test
    fun streamProfilesAreClampedToSafeSet() {
        val p1 = RemoteStreamProfiles.negotiate(960, 15, 1_000_000)
        assertEquals(960, p1.maxSize)
        assertEquals(15, p1.fps)
        assertEquals(1_000_000, p1.bitrate)

        val p2 = RemoteStreamProfiles.negotiate(1280, 30, 4_000_000)
        assertEquals(1280, p2.maxSize)
        assertEquals(30, p2.fps)
        assertEquals(4_000_000, p2.bitrate)

        val p3 = RemoteStreamProfiles.negotiate(1920, 30, 8_000_000)
        assertEquals(1920, p3.maxSize)
        assertEquals(30, p3.fps)
        assertEquals(8_000_000, p3.bitrate)

        val p4 = RemoteStreamProfiles.negotiate(1920, 60, 15_000_000)
        assertEquals(1920, p4.maxSize)
        assertEquals(60, p4.fps)
        assertEquals(15_000_000, p4.bitrate)

        val capped = RemoteStreamProfiles.negotiate(4096, 120, 50_000_000)
        assertEquals(1920, capped.maxSize)
        assertEquals(60, capped.fps)
        assertEquals(15_000_000, capped.bitrate)

        val lowerBitrate = RemoteStreamProfiles.negotiate(1280, 60, 2_000_000)
        assertEquals(1280, lowerBitrate.maxSize)
        assertEquals(30, lowerBitrate.fps)
        assertEquals(2_000_000, lowerBitrate.bitrate)

        val tooSmall = RemoteStreamProfiles.negotiate(320, 5, 100_000)
        assertEquals(960, tooSmall.maxSize)
        assertEquals(15, tooSmall.fps)
        assertEquals(1_000_000, tooSmall.bitrate)
    }

    @Test
    fun h264PacketizerSplitsConfigAndOneAccessUnitPerMessage() {
        val start = byteArrayOf(0, 0, 0, 1)
        val sps = byteArrayOf(0x67, 0x42, 0x00)
        val pps = byteArrayOf(0x68, 0xCE.toByte(), 0x01)
        val idr = byteArrayOf(0x65, 0x11, 0x22)
        val inter = byteArrayOf(0x41, 0x01)

        val configOnly = start + sps + start + pps
        val configPackets = H264Packetizer.packetize(configOnly, codecConfig = true, keyFrame = false, ptsUs = 999L)
        assertEquals(1, configPackets.size)
        assertEquals(H264Packetizer.FLAG_CONFIG, configPackets[0].flags)
        assertEquals(0L, configPackets[0].ptsUs)
        assertArrayEquals(configOnly, configPackets[0].data)

        val keyOnly = start + idr
        val keyPackets = H264Packetizer.packetize(keyOnly, codecConfig = false, keyFrame = true, ptsUs = 123_456L)
        assertEquals(1, keyPackets.size)
        assertEquals(H264Packetizer.FLAG_KEYFRAME, keyPackets[0].flags)
        assertEquals(123_456L, keyPackets[0].ptsUs)
        assertArrayEquals(keyOnly, keyPackets[0].data)

        // Some encoders prepend SPS/PPS to the first IDR in one buffer: split into two messages.
        val mixed = start + sps + start + pps + start + idr
        val mixedPackets = H264Packetizer.packetize(mixed, codecConfig = false, keyFrame = false, ptsUs = 42L)
        assertEquals(2, mixedPackets.size)
        assertEquals(H264Packetizer.FLAG_CONFIG, mixedPackets[0].flags)
        assertEquals(0L, mixedPackets[0].ptsUs)
        assertArrayEquals(start + sps + start + pps, mixedPackets[0].data)
        assertEquals(H264Packetizer.FLAG_KEYFRAME, mixedPackets[1].flags)
        assertEquals(42L, mixedPackets[1].ptsUs)
        assertArrayEquals(start + idr, mixedPackets[1].data)

        val threeByte = byteArrayOf(0, 0, 1, 0x41, 0x01)
        val interPackets = H264Packetizer.packetize(threeByte, codecConfig = false, keyFrame = false, ptsUs = 77L)
        assertEquals(1, interPackets.size)
        assertEquals(0, interPackets[0].flags)
        assertArrayEquals(start + inter, interPackets[0].data)

        val rawNal = byteArrayOf(0x41, 0x02)
        val rawPackets = H264Packetizer.packetize(rawNal, codecConfig = false, keyFrame = false, ptsUs = 88L)
        assertEquals(1, rawPackets.size)
        assertArrayEquals(start + rawNal, rawPackets[0].data)
    }

    @Test
    fun dpadFallbackMapsTouchAndScrollToGlobalActions() {
        assertEquals(emptyList<Int>(), RemoteDpadFallback.scrollActions(0f))
        assertEquals(listOf(RemoteDpadFallback.DPAD_DOWN), RemoteDpadFallback.scrollActions(0.2f))
        assertEquals(
            listOf(RemoteDpadFallback.DPAD_DOWN, RemoteDpadFallback.DPAD_DOWN),
            RemoteDpadFallback.scrollActions(1.5f),
        )
        assertEquals(
            listOf(
                RemoteDpadFallback.DPAD_UP,
                RemoteDpadFallback.DPAD_UP,
                RemoteDpadFallback.DPAD_UP,
            ),
            RemoteDpadFallback.scrollActions(-3f),
        )
        assertEquals(8, RemoteDpadFallback.scrollActions(100f).size)
        assertEquals(8, RemoteDpadFallback.scrollActions(-100f).size)

        assertEquals(
            listOf(RemoteDpadFallback.DPAD_CENTER),
            RemoteDpadFallback.touchActions(
                points = listOf(100f to 100f),
                startX = 100f,
                startY = 100f,
                width = 1920,
                height = 1080,
                moved = false,
            ),
        )
        assertEquals(
            listOf(RemoteDpadFallback.DPAD_DOWN),
            RemoteDpadFallback.touchActions(
                points = listOf(500f to 500f, 500f to 200f),
                startX = 500f,
                startY = 500f,
                width = 1920,
                height = 1080,
                moved = true,
            ),
        )
        assertEquals(
            listOf(RemoteDpadFallback.DPAD_UP),
            RemoteDpadFallback.touchActions(
                points = listOf(500f to 500f, 500f to 800f),
                startX = 500f,
                startY = 500f,
                width = 1920,
                height = 1080,
                moved = true,
            ),
        )
        assertEquals(
            listOf(RemoteDpadFallback.DPAD_RIGHT),
            RemoteDpadFallback.touchActions(
                points = listOf(800f to 500f, 300f to 500f),
                startX = 800f,
                startY = 500f,
                width = 1920,
                height = 1080,
                moved = true,
            ),
        )
        assertEquals(
            listOf(RemoteDpadFallback.DPAD_LEFT),
            RemoteDpadFallback.touchActions(
                points = listOf(300f to 500f, 500f to 500f),
                startX = 300f,
                startY = 500f,
                width = 1920,
                height = 1080,
                moved = true,
            ),
        )
    }

    @Test
    fun touchPermissionIsOffByDefaultAndPersists() {
        val dir = Files.createTempDirectory("tvware-touch-store").toFile()
        try {
            val file = File(dir, "devices.json")
            val store = RemoteDeviceStore(file)
            assertFalse(store.isTouchEnabled())
            store.setTouchEnabled(true)
            assertTrue(store.isTouchEnabled())
            assertTrue(RemoteDeviceStore(file).isTouchEnabled())
            store.setTouchEnabled(false)
            assertFalse(RemoteDeviceStore(file).isTouchEnabled())
        } finally {
            dir.deleteRecursively()
        }
    }
}
