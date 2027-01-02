package com.tvware.launcher.sleep

import android.view.Gravity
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
        "quality",
        "video",
        "svg",
    )

    @Test
    fun itemOrderMatchesSpecifiedSevenPanelItems() {
        assertEquals(expectedOrder, ControlPanelItem.entries.map { it.key })
        assertEquals(expectedOrder, CONTROL_PANEL_ITEM_KEYS)
        expectedOrder.forEachIndexed { index, key ->
            assertEquals(index, controlPanelIndexForKey(key))
        }
        assertEquals(0, controlPanelIndexForKey("unknown"))
        assertEquals(0, controlPanelIndexForKey("timer"))
        assertEquals(2, controlPanelIndexForKey("sleep_timer"))
        assertEquals(3, controlPanelIndexForKey("bluetooth"))
        assertEquals(4, controlPanelIndexForKey("quality"))
        assertEquals(0, controlPanelIndexForKey("resolution"))
    }

    @Test
    fun scaleVisibilityTracksAvailableProgressAndHidesBluetoothAndQuality() {
        assertTrue(controlPanelHasScale("brightness", 0.5f))
        assertTrue(controlPanelHasScale("gain", 0.5f))
        assertTrue(controlPanelHasScale("sleep_timer", 0.5f))
        assertTrue(controlPanelHasScale("sleep_timer", 0f))
        assertFalse(controlPanelHasScale("sleep_timer", null))
        assertFalse(controlPanelHasScale("bluetooth", 0.5f))
        assertFalse(controlPanelHasScale("bluetooth", null))
        assertFalse(controlPanelHasScale("quality", 0.5f))
        assertFalse(controlPanelHasScale("quality", null))
        assertFalse(controlPanelHasScale("resolution", null))
        assertFalse(controlPanelHasScale("video", null))
        assertFalse(controlPanelHasScale("svg", null))
    }

    @Test
    fun upAndDownCycleWrapsBothWays() {
        val carousel = ControlPanelCarousel()
        carousel.snapTo(0)
        assertEquals(0, carousel.selectedIndex)
        assertTrue(carousel.select(6))
        assertEquals(-1, carousel.targetIndex)
        assertEquals(6, carousel.selectedIndex)
        carousel.setPositionForFrame(carousel.targetIndex.toFloat())
        assertTrue(carousel.select(0))
        assertEquals(0, carousel.targetIndex)
        assertEquals(0, carousel.selectedIndex)

        newCarouselAt(6).let { atSvg ->
            assertTrue(atSvg.select(0))
            assertEquals(7, atSvg.targetIndex)
            assertEquals(0, atSvg.selectedIndex)
            assertTrue(atSvg.select(6))
            assertEquals(6, atSvg.targetIndex)
            assertEquals(6, atSvg.selectedIndex)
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
        assertTrue(wrapped.select(6))
        wrapped.setPositionForFrame(-0.6f)
        assertTrue(wrapped.select(5))
        assertEquals(-2, wrapped.targetIndex)
        assertEquals(5, wrapped.selectedIndex)
        assertEquals(-0.6f, wrapped.position, 0.0001f)
    }

    @Test
    fun restShowsFiveSharpAndLightlyBlurredIcons() {
        assertEquals(2, CAROUSEL_VISIBLE_RADIUS)
        val slots = computeCarouselSlots(0f)
        assertEquals(5, slots.size)
        assertEquals(listOf(-2f, -1f, 0f, 1f, 2f), slots.map { it.offset }.sorted())
        val byOffset = slots.associateBy { it.offset }
        assertEquals(1f, byOffset.getValue(0f).scale, 0.0001f)
        assertEquals(1f, byOffset.getValue(0f).alpha, 0.0001f)
        assertEquals(0f, byOffset.getValue(0f).blur, 0.0001f)
        assertEquals(1f, byOffset.getValue(0f).sharpness, 0.0001f)
        for (offset in listOf(-1f, 1f)) {
            assertEquals(0.75f, byOffset.getValue(offset).scale, 0.0001f)
            assertEquals(0.75f, byOffset.getValue(offset).alpha, 0.0001f)
            assertEquals(0f, byOffset.getValue(offset).blur, 0.0001f)
            assertEquals(1f, byOffset.getValue(offset).sharpness, 0.0001f)
        }
        for (offset in listOf(-2f, 2f)) {
            assertEquals(0.5f, byOffset.getValue(offset).scale, 0.0001f)
            assertEquals(0.5f, byOffset.getValue(offset).alpha, 0.0001f)
            assertEquals(1f, byOffset.getValue(offset).blur, 0.0001f)
            assertEquals(0f, byOffset.getValue(offset).sharpness, 0.0001f)
        }
        assertTrue(computeCarouselSlots(0.5f).all { abs(it.offset) <= 2f })
    }

    @Test
    fun panelIsVerticallyCenteredAndHasRoundedGlassBounds() {
        assertEquals(Gravity.START or Gravity.CENTER_VERTICAL, controlPanelVerticalGravity())
        val layout = ControlPanelLayout()
        assertEquals(layout.heightDp / 2f, layout.centerYdp, 0f)
        assertEquals(layout.heightDp - layout.centerYdp, layout.centerYdp, 0f)
        assertEquals(1f, layout.glassBorderDp, 0f)
        assertEquals(28f, layout.glassCornerRadiusDp, 0f)
        assertEquals(1.5f, controlPanelBlurRadiusDp(1f), 0.0001f)
        assertEquals(0f, controlPanelBlurRadiusDp(0f), 0f)
        assertEquals(54f, layout.slotSpacingDp, 0f)
    }

    @Test
    fun qualityScalesKeepGapBetweenUpperTrackAndLowerLabelWithBottomRoom() {
        val layout = ControlPanelLayout()
        assertEquals(38f, layout.scaleSpacingDp, 0f)
        assertEquals(layout.scaleYdp + layout.scaleSpacingDp, layout.secondScaleYdp, 0f)
        val upperBottom = layout.scaleYdp +
            layout.scaleArrowHeadDp +
            layout.scaleArrowShadowDyDp
        val lowerLabelTop = layout.secondScaleYdp -
            layout.qualityLabelBaselineOffsetDp -
            layout.qualityLabelAscentDp
        assertTrue(
            "lower quality label overlaps upper scale: gap=${lowerLabelTop - upperBottom}dp",
            lowerLabelTop - upperBottom >= layout.qualityMinGapDp,
        )
        assertTrue(
            "lower quality scale leaves no bottom room",
            layout.secondScaleYdp +
                layout.scaleArrowHeadDp +
                layout.scaleArrowShadowDyDp +
                layout.qualityBottomMarginDp <= layout.heightDp,
        )
    }

    @Test
    fun movingNextMovesOldCenterUpAndIncomingCenterRisesFromBelow() {
        val slots = computeCarouselSlots(0.25f)
        assertTrue(slots.size <= 5)
        assertEquals(setOf(0, 1, 2, 5, 6), slots.map { it.itemIndex }.toSet())
        val fadingOuter = slotFor(slots, 5)!!
        assertEquals(-2f, fadingOuter.offset, 0.0001f)
        assertEquals(1f, fadingOuter.blur, 0.0001f)
        assertTrue(fadingOuter.alpha in 0.01f..0.49f)
        val oldCenter = slotFor(slots, 0)!!
        val incoming = slotFor(slots, 1)!!
        assertTrue(oldCenter.offset < 0f)
        assertTrue(incoming.offset > 0f)
        assertTrue(incoming.offset < 1f)
        assertEquals(0f, oldCenter.blur, 0.0001f)
        assertEquals(0f, incoming.blur, 0.0001f)
        assertTrue(incoming.alpha in 0.75f..1f)
        assertTrue(incoming.scale in 0.75f..1f)
        assertTrue(oldCenter.alpha in 0.75f..1f)
        assertTrue(oldCenter.scale in 0.75f..1f)

        val outer = slotFor(slots, 2)!!
        assertEquals(1.75f, outer.offset, 0.0001f)
        assertTrue(outer.blur in 0.01f..1f)
        assertTrue(outer.scale in 0.5f..0.75f)
        assertTrue(outer.alpha in 0.5f..0.75f)

        val prevSlots = computeCarouselSlots(-0.25f)
        val oldCenterMovingDown = slotFor(prevSlots, 0)!!
        val incomingFromTop = slotFor(prevSlots, 6)!!
        assertTrue(oldCenterMovingDown.offset > 0f)
        assertTrue(incomingFromTop.offset < 0f)
        assertTrue(abs(incomingFromTop.offset) < 1f)
    }

    @Test
    fun outerSlotsFadeAcrossNeighborFramesByIconIdentity() {
        val rest = computeCarouselSlots(0f).associateBy { it.itemIndex }
        assertEquals(setOf(0, 1, 2, 5, 6), rest.keys)

        val next = computeCarouselSlots(0.01f).associateBy { it.itemIndex }
        assertEquals(rest.keys, next.keys)
        val leavingBottom = next.getValue(5)
        assertEquals(-2f, leavingBottom.offset, 0.0001f)
        assertEquals(1f, leavingBottom.blur, 0.0001f)
        assertEquals(0.5f, leavingBottom.scale, 0.0001f)
        assertTrue(leavingBottom.alpha > 0f && leavingBottom.alpha < 0.5f)
        assertTrue(computeCarouselSlots(0.01f).all { abs(it.offset) <= 2f })

        val prev = computeCarouselSlots(-0.01f).associateBy { it.itemIndex }
        assertEquals(rest.keys, prev.keys)
        val leavingTop = prev.getValue(2)
        assertEquals(2f, leavingTop.offset, 0.0001f)
        assertEquals(1f, leavingTop.blur, 0.0001f)
        assertTrue(leavingTop.alpha > 0f && leavingTop.alpha < 0.5f)

        val cycleRest = computeCarouselSlots(7f).associateBy { it.itemIndex }
        assertEquals(rest.keys, cycleRest.keys)
        assertEquals(rest.getValue(0).offset, cycleRest.getValue(0).offset, 0.0001f)
        assertEquals(rest.getValue(5).offset, cycleRest.getValue(5).offset, 0.0001f)

        val cycleNext = computeCarouselSlots(7.01f).associateBy { it.itemIndex }
        assertEquals(rest.keys, cycleNext.keys)
        assertEquals(-2f, cycleNext.getValue(5).offset, 0.0001f)
        assertTrue(cycleNext.getValue(5).alpha > 0f && cycleNext.getValue(5).alpha < 0.5f)

        val cyclePrev = computeCarouselSlots(6.99f).associateBy { it.itemIndex }
        assertEquals(rest.keys, cyclePrev.keys)
        assertEquals(2f, cyclePrev.getValue(2).offset, 0.0001f)
        assertTrue(cyclePrev.getValue(2).alpha > 0f && cyclePrev.getValue(2).alpha < 0.5f)
    }

    @Test
    fun outerSlotsFadeOutTowardHalfSlotWithoutJumping() {
        val at49 = computeCarouselSlots(0.49f).associateBy { it.itemIndex }
        val mid = computeCarouselSlots(0.5f).associateBy { it.itemIndex }
        val at51 = computeCarouselSlots(0.51f).associateBy { it.itemIndex }

        assertEquals(setOf(0, 1, 2, 5, 6), at49.keys)
        assertEquals(setOf(0, 1, 2, 6), mid.keys)
        assertEquals(setOf(0, 1, 2, 3, 6), at51.keys)

        val leaving = at49.getValue(5)
        assertEquals(-2f, leaving.offset, 0.0001f)
        assertEquals(1f, leaving.blur, 0.0001f)
        assertTrue(leaving.alpha > 0f && leaving.alpha < 0.05f)
        assertNull(mid[5])
        assertNull(mid[3])

        val entering = at51.getValue(3)
        assertEquals(2f, entering.offset, 0.0001f)
        assertEquals(1f, entering.blur, 0.0001f)
        assertTrue(entering.alpha > 0f && entering.alpha < 0.05f)
        listOf(at49, mid, at51).forEach { slots ->
            assertTrue(slots.size <= 5)
            assertTrue(slots.values.all { abs(it.offset) <= 2f })
        }
    }

    @Test
    fun slotsRemainContinuousCrossingEachIntegerInBothDirections() {
        for (center in listOf(0f, 1f, 7f)) {
            val before = computeCarouselSlots(center - 0.01f).associateBy { it.itemIndex }
            val at = computeCarouselSlots(center).associateBy { it.itemIndex }
            val after = computeCarouselSlots(center + 0.01f).associateBy { it.itemIndex }
            assertEquals(5, at.size)
            assertEquals(at.keys, before.keys)
            assertEquals(at.keys, after.keys)
            assertEquals(setOf(-2f, -1f, 0f, 1f, 2f), at.values.map { it.offset }.toSet())
            for ((item, slot) in at) {
                val earlier = before.getValue(item)
                val later = after.getValue(item)
                assertTrue(earlier.alpha in 0.0001f..1f)
                assertTrue(later.alpha in 0.0001f..1f)
                assertTrue(abs(earlier.offset) <= 2f)
                assertTrue(abs(later.offset) <= 2f)
                if (abs(slot.offset) == 2f) {
                    assertTrue(abs(earlier.alpha - 0.5f) < 0.01f)
                    assertTrue(abs(later.alpha - 0.5f) < 0.01f)
                }
            }
        }
    }

    @Test
    fun carouselNeverDrawsMoreThanFiveSlotsOrBeyondRadiusTwo() {
        var position = -4f
        while (position <= 4f) {
            val slots = computeCarouselSlots(position)
            assertTrue("sixth slot at $position", slots.size <= 5)
            assertTrue(slots.all { abs(it.offset) <= 2f + 0.0001f })
            assertTrue(slots.all { it.blur in 0f..1f })
            assertTrue(slots.all { it.blur == 0f || abs(it.offset) >= 1f })
            position += 0.01f
        }
        val atBoundary = computeCarouselSlots(0.9999f)
        assertTrue(atBoundary.size <= 5)
        assertNull(slotFor(atBoundary, 5))
        val fadingPastTwo = slotFor(atBoundary, 3)!!
        assertEquals(2f, fadingPastTwo.offset, 0.0001f)
        assertEquals(1f, fadingPastTwo.blur, 0.0001f)
        assertTrue(fadingPastTwo.alpha > 0f && fadingPastTwo.alpha < 0.5f)
    }

    @Test
    fun layoutKeepsIconsCarouselAndScaleInsideBoundsWithoutClipping() {
        val layout = ControlPanelLayout()
        assertEquals(360, layout.widthDp)
        assertEquals(300, layout.heightDp)
        assertEquals(150f, layout.centerYdp, 0f)
        assertEquals(54f, layout.slotSpacingDp, 0f)
        assertTrue(layout.iconLeftDp >= 0f)
        assertTrue(layout.iconCenterXdp > layout.iconLeftDp)
        assertTrue(layout.iconLeftDp + layout.iconSizeDp < layout.textLeftDp)
        assertTrue(layout.maxTextWidthDp > 200f)
        assertTrue(layout.scaleLeftDp >= layout.textLeftDp)
        assertTrue(layout.scaleRightDp <= layout.widthDp)
        assertTrue(layout.scaleYdp > layout.hintBaselineDp)
        assertTrue(layout.secondScaleYdp > layout.scaleYdp)
        assertTrue(layout.secondScaleYdp + 8f <= layout.heightDp)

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
                assertTrue("right overlaps right column at $position/${slot.itemIndex}", right <= layout.textLeftDp)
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
    fun overlayOffsetUsesSafeLeftXAndCenteredPanelFits1920x1080() {
        val offset = controlPanelOverlayOffsetPx(1920)
        assertEquals(96, offset.xPx)

        val small = controlPanelOverlayOffsetPx(1280)
        assertEquals(64, small.xPx)

        val smallInsets = controlPanelOverlayOffsetPx(1920, insetLeftPx = 120)
        assertEquals(120, smallInsets.xPx)
        val equalInsets = controlPanelOverlayOffsetPx(1920, insetLeftPx = 96)
        assertEquals(96, equalInsets.xPx)
        val largeInsets = controlPanelOverlayOffsetPx(1920, insetLeftPx = 200)
        assertEquals(200, largeInsets.xPx)
        val negativeInsets = controlPanelOverlayOffsetPx(1920, insetLeftPx = -10)
        assertEquals(96, negativeInsets.xPx)

        val layout = ControlPanelLayout()
        for (density in listOf(1f, 1.5f, 2f, 2.5f, 3f, 3.5f)) {
            val panelLeft = offset.xPx.toFloat()
            val panelRight = panelLeft + layout.widthDp * density
            val panelHeight = layout.heightDp * density
            val panelTop = (1080f - panelHeight) / 2f
            val panelBottom = panelTop + panelHeight
            assertTrue("panel too wide at density $density", panelRight <= 1920 - offset.xPx)
            assertTrue("panel clipped top at density $density", panelTop >= 0f)
            assertTrue("panel clipped bottom at density $density", panelBottom <= 1080f)
            assertEquals(540f, (panelTop + panelBottom) / 2f, 0.01f)
            assertTrue("panel left of safe margin", panelLeft >= 64f)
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
