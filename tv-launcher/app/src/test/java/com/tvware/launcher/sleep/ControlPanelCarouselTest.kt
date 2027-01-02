package com.tvware.launcher.sleep

import com.tvware.launcher.data.ControlPanelItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ControlPanelCarouselTest {
    private val expectedOrder = listOf(
        "brightness",
        "gain",
        "sleep_timer",
        "bluetooth",
        "resolution",
        "blur",
        "video",
        "svg",
    )

    @Test
    fun itemOrderMatchesSpecifiedEightPanelItems() {
        assertEquals(expectedOrder, ControlPanelItem.entries.map { it.key })
        assertEquals(expectedOrder, CONTROL_PANEL_ITEM_KEYS)
        expectedOrder.forEachIndexed { index, key ->
            assertEquals(index, controlPanelIndexForKey(key))
        }
        assertEquals(0, controlPanelIndexForKey("unknown"))
        assertEquals(0, controlPanelIndexForKey("timer"))
        assertEquals(2, controlPanelIndexForKey("sleep_timer"))
        assertEquals(3, controlPanelIndexForKey("bluetooth"))
    }

    @Test
    fun scaleVisibilityTracksAvailableProgressAndHidesBluetooth() {
        assertTrue(controlPanelHasScale("brightness", 0.5f))
        assertTrue(controlPanelHasScale("gain", 0.5f))
        assertTrue(controlPanelHasScale("blur", 0.5f))
        assertTrue(controlPanelHasScale("sleep_timer", 0.5f))
        assertTrue(controlPanelHasScale("sleep_timer", 0f))
        assertFalse(controlPanelHasScale("sleep_timer", null))
        assertFalse(controlPanelHasScale("bluetooth", 0.5f))
        assertFalse(controlPanelHasScale("bluetooth", null))
        assertFalse(controlPanelHasScale("resolution", null))
        assertFalse(controlPanelHasScale("video", null))
        assertFalse(controlPanelHasScale("svg", null))
    }

    @Test
    fun upAndDownCycleWrapsBothWays() {
        val carousel = ControlPanelCarousel()
        carousel.snapTo(0)
        assertEquals(0, carousel.selectedIndex)
        assertTrue(carousel.select(7))
        assertEquals(-1, carousel.targetIndex)
        assertEquals(7, carousel.selectedIndex)
        carousel.setPositionForFrame(carousel.targetIndex.toFloat())
        assertTrue(carousel.select(0))
        assertEquals(0, carousel.targetIndex)
        assertEquals(0, carousel.selectedIndex)

        newCarouselAt(7).let { atSvg ->
            assertTrue(atSvg.select(0))
            assertEquals(8, atSvg.targetIndex)
            assertEquals(0, atSvg.selectedIndex)
            assertTrue(atSvg.select(7))
            assertEquals(7, atSvg.targetIndex)
            assertEquals(7, atSvg.selectedIndex)
        }
    }

    @Test
    fun sameItemValueUpdateDoesNotMoveOrRestartCarousel() {
        val carousel = ControlPanelCarousel()
        carousel.snapTo(0)
        assertTrue(carousel.select(1))
        carousel.setPositionForFrame(0.35f)
        assertFalse(carousel.select(1))
        assertEquals(1, carousel.targetIndex)
        assertEquals(0.35f, carousel.position, 0.0001f)
    }

    @Test
    fun rapidTransitionsRetargetFromCurrentPosition() {
        val carousel = ControlPanelCarousel()
        carousel.snapTo(0)
        assertTrue(carousel.select(1))
        carousel.setPositionForFrame(0.4f)
        assertTrue(carousel.select(2))
        assertEquals(2, carousel.targetIndex)
        assertEquals(0.4f, carousel.position, 0.0001f)
        assertEquals(1.6f, carousel.targetIndex - carousel.position, 0.0001f)

        assertTrue(carousel.select(1))
        assertEquals(1, carousel.targetIndex)
        assertEquals(0.4f, carousel.position, 0.0001f)
        assertEquals(0.6f, carousel.targetIndex - carousel.position, 0.0001f)

        val wrapped = newCarouselAt(0)
        assertTrue(wrapped.select(7))
        wrapped.setPositionForFrame(-0.6f)
        assertTrue(wrapped.select(6))
        assertEquals(-2, wrapped.targetIndex)
        assertEquals(6, wrapped.selectedIndex)
        assertEquals(-0.6f, wrapped.position, 0.0001f)
    }

    @Test
    fun slotsAtRestHaveSharpCenterAndBlurredNeighbors() {
        val slots = computeCarouselSlots(0f)
        assertEquals(3, slots.size)
        val center = slotFor(slots, 0)
        assertNotNull(center)
        assertEquals(0f, center!!.offset, 0.0001f)
        assertEquals(1f, center.scale, 0.0001f)
        assertEquals(1f, center.alpha, 0.0001f)
        assertEquals(0f, center.blur, 0.0001f)
        assertEquals(1f, center.sharpness, 0.0001f)

        for ((item, sign) in listOf(1 to 1, 7 to -1)) {
            val neighbor = slotFor(slots, item)!!
            assertEquals(sign.toFloat(), neighbor.offset, 0.0001f)
            assertTrue(neighbor.scale < 0.7f)
            assertTrue(neighbor.alpha in 0.25f..0.6f)
            assertEquals(1f, neighbor.blur, 0.0001f)
            assertEquals(0f, neighbor.sharpness, 0.0001f)
        }
        assertNull(slotFor(slots, 2))
        assertNull(slotFor(slots, 6))
    }

    @Test
    fun movingNextMovesOldCenterUpAndIncomingCenterRisesFromBelow() {
        val slots = computeCarouselSlots(0.25f)
        val oldCenter = slotFor(slots, 0)!!
        val incoming = slotFor(slots, 1)!!
        assertTrue(oldCenter.offset < 0f)
        assertTrue(incoming.offset > 0f)
        assertTrue(incoming.offset < 1f)
        assertTrue(oldCenter.blur > 0f)
        assertTrue(incoming.blur in 0f..1f)
        assertTrue(incoming.alpha in 0.42f..1f)
        assertTrue(incoming.scale in 0.58f..1f)

        val prevSlots = computeCarouselSlots(-0.25f)
        val oldCenterMovingDown = slotFor(prevSlots, 0)!!
        val incomingFromTop = slotFor(prevSlots, 7)!!
        assertTrue(oldCenterMovingDown.offset > 0f)
        assertTrue(incomingFromTop.offset < 0f)
        assertTrue(abs(incomingFromTop.offset) < 1f)
    }

    @Test
    fun outgoingAndIncomingIconsFadeOutBeforeLeavingVisibleSlots() {
        val slots = computeCarouselSlots(0.85f)
        val incomingNext = slotFor(slots, 2)
        assertNotNull(incomingNext)
        assertTrue(incomingNext!!.alpha in 0.02f..0.42f)

        val beyond = computeCarouselSlots(3f - CAROUSEL_MAX_VISIBLE_OFFSET - 0.01f)
        assertNull(slotFor(beyond, 3))
        assertTrue(beyond.all { abs(it.offset) <= CAROUSEL_MAX_VISIBLE_OFFSET })
    }

    @Test
    fun layoutKeepsIconsCarouselAndScaleInsideBoundsWithoutClipping() {
        val layout = ControlPanelLayout()
        assertEquals(360, layout.widthDp)
        assertEquals(204, layout.heightDp)
        assertTrue(layout.iconLeftDp >= 0f)
        assertTrue(layout.iconCenterXdp > layout.iconLeftDp)
        assertTrue(layout.iconLeftDp + layout.iconSizeDp < layout.textLeftDp)
        assertTrue(layout.maxTextWidthDp > 200f)
        assertTrue(layout.scaleLeftDp >= 0f)
        assertTrue(layout.scaleRightDp <= layout.widthDp)
        assertTrue(layout.scaleYdp > layout.centerYdp + layout.iconSizeDp / 2f)

        val scaleBottom = layout.scaleYdp + 2f
        val nextAtRest = layout.iconCenterYdp(1f) - (layout.iconSizeDp / 2f + layout.blurredPaddingDp) * CAROUSEL_NEIGHBOR_SCALE
        assertTrue("next icon must not collide with scale", nextAtRest > scaleBottom)

        var sampled = 0
        var position = -4f
        while (position <= 4f) {
            for (slot in computeCarouselSlots(position)) {
                val centerY = layout.iconCenterYdp(slot.offset)
                val halfExtent = (layout.iconSizeDp / 2f + layout.blurredPaddingDp) * slot.scale
                assertTrue("top clipped at $position/${slot.itemIndex}", centerY - halfExtent >= 0f)
                assertTrue("bottom clipped at $position/${slot.itemIndex}", centerY + halfExtent <= layout.heightDp)
                val left = layout.iconCenterXdp - halfExtent
                val right = layout.iconCenterXdp + halfExtent
                assertTrue("left clipped at $position/${slot.itemIndex}", left >= 0f)
                assertTrue("right clipped at $position/${slot.itemIndex}", right <= layout.widthDp)
                sampled++
            }
            position += 0.05f
        }
        assertTrue(sampled > 300)

        val clampedScale = fitTextScale(measuredWidth = 548f, maxWidth = layout.maxTextWidthDp)
        assertEquals(CAROUSEL_MIN_TEXT_SCALE, clampedScale, 0.0001f)
        assertTrue("text must not shrink below readable minimum", clampedScale >= CAROUSEL_MIN_TEXT_SCALE)
        val partialScale = fitTextScale(measuredWidth = 300f, maxWidth = layout.maxTextWidthDp)
        assertTrue(partialScale > CAROUSEL_MIN_TEXT_SCALE)
        assertEquals(layout.maxTextWidthDp, 300f * partialScale, 0.01f)
        assertEquals(1f, fitTextScale(measuredWidth = 100f, maxWidth = layout.maxTextWidthDp), 0.0001f)
        assertEquals(1f, fitTextScale(measuredWidth = 0f, maxWidth = layout.maxTextWidthDp), 0.0001f)
    }

    @Test
    fun contentAlphaFadesWithCentralIconAndOutgoingTextClearsEarly() {
        assertEquals(1f, controlPanelContentAlpha(0f), 0.0001f)
        assertEquals(0f, controlPanelContentAlpha(1f), 0.0001f)
        assertEquals(0f, controlPanelOutgoingAlpha(0f), 0.0001f)
        assertEquals(1f, controlPanelOutgoingAlpha(1f), 0.0001f)
        assertTrue(controlPanelContentAlpha(0.2f) > controlPanelContentAlpha(0.5f))
        assertTrue(controlPanelContentAlpha(0.5f) > controlPanelContentAlpha(0.8f))
        assertTrue(controlPanelContentAlpha(0.5f) in 0.2f..0.5f)
        assertEquals(0f, controlPanelOutgoingAlpha(0.5f), 0.0001f)
        assertTrue(controlPanelOutgoingAlpha(0.9f) > 0.7f)
        assertEquals(0f, controlPanelOutgoingAlpha(0.1f), 0.0001f)
    }

    @Test
    fun bottomLeftOverlayOffsetUsesOverscanMarginAndFits1920x1080() {
        val offset = controlPanelOverlayOffsetPx(1920, 1080)
        assertEquals(96, offset.xPx)
        assertEquals(54, offset.yPx)

        val small = controlPanelOverlayOffsetPx(1280, 720)
        assertEquals(64, small.xPx)
        assertEquals(36, small.yPx)

        val smallInsets = controlPanelOverlayOffsetPx(1920, 1080, insetLeftPx = 120, insetBottomPx = 30)
        assertEquals(120, smallInsets.xPx)
        assertEquals(54, smallInsets.yPx)
        val equalInsets = controlPanelOverlayOffsetPx(1920, 1080, insetLeftPx = 96, insetBottomPx = 54)
        assertEquals(96, equalInsets.xPx)
        assertEquals(54, equalInsets.yPx)
        val largeInsets = controlPanelOverlayOffsetPx(1920, 1080, insetLeftPx = 200, insetBottomPx = 90)
        assertEquals(200, largeInsets.xPx)
        assertEquals(90, largeInsets.yPx)

        val layout = ControlPanelLayout()
        for (density in listOf(1f, 1.5f, 2f, 2.5f, 3f, 3.5f)) {
            val panelLeft = offset.xPx.toFloat()
            val panelRight = panelLeft + layout.widthDp * density
            val panelBottom = offset.yPx.toFloat()
            val panelTop = panelBottom + layout.heightDp * density
            assertTrue("panel too wide at density $density", panelRight <= 1920 - offset.xPx)
            assertTrue("panel too tall at density $density", panelTop <= 1080 - offset.yPx)
            assertTrue("panel starts left of safe margin", panelLeft >= 96f)
            assertTrue("panel starts below safe margin", panelBottom >= 54f)
        }
    }

    @Test
    fun animationDurationScalesWithDistanceAndClamps() {
        assertEquals(0L, carouselDurationMs(0f))
        assertEquals(CAROUSEL_MIN_DURATION_MS, carouselDurationMs(0.05f))
        assertEquals(CAROUSEL_DURATION_PER_SLOT_MS, carouselDurationMs(1f))
        assertEquals(CAROUSEL_MAX_DURATION_MS, carouselDurationMs(10f))
        assertTrue(carouselDurationMs(0.75f) > carouselDurationMs(0.5f))
    }

    private fun newCarouselAt(index: Int): ControlPanelCarousel = ControlPanelCarousel().apply {
        snapTo(index)
    }

    private fun slotFor(slots: List<CarouselSlot>, itemIndex: Int): CarouselSlot? =
        slots.firstOrNull { it.itemIndex == itemIndex }
}
