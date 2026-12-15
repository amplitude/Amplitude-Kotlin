package com.amplitude.android.internal.locators

import android.content.Context
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import androidx.test.core.app.ApplicationProvider
import com.amplitude.android.FrustrationAnalyticsUtils
import com.amplitude.android.internal.ViewHierarchyScanner.findTarget
import com.amplitude.android.internal.ViewTarget
import com.amplitude.android.internal.gestures.GestureActions
import com.amplitude.android.internal.resolvedFor
import com.amplitude.common.Logger
import io.mockk.mockk
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(manifest = Config.NONE)
class DeclaredGestureTargetTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `a long press on a clickable child is not reported on its long-clickable parent`() {
        val parent = FrameLayout(context)
        parent.isLongClickable = true
        val child = Button(context)
        parent.addView(child)

        val hit = parent.layoutAndFindTarget(child)

        assertSame(child, hit?.view)
        assertNull(hit?.resolvedFor(GestureActions.LONG_PRESS))
    }

    @Test
    fun `a tap on a slider is not reported on its clickable parent`() {
        val parent = FrameLayout(context)
        parent.isClickable = true
        val slider = SeekBar(context)
        slider.isClickable = false
        parent.addView(slider)

        val hit = parent.layoutAndFindTarget(slider)

        assertSame(slider, hit?.view)
        assertNull(hit?.resolvedFor(GestureActions.TOUCH))
    }

    @Test
    fun `a tap on a disabled slider is reported on its clickable parent`() {
        val parent = FrameLayout(context)
        parent.isClickable = true
        val slider = SeekBar(context)
        slider.isEnabled = false
        parent.addView(slider)

        val hit = parent.layoutAndFindTarget(slider)

        assertSame(parent, hit?.resolvedFor(GestureActions.TOUCH)?.view)
    }

    @Test
    fun `a switch drag changes its value instead of panning`() {
        val switch = Switch(context)
        switch.isClickable = true
        val parent = FrameLayout(context)
        parent.addView(switch)

        val hit = parent.layoutAndFindTarget(switch)

        assertSame(switch, hit?.resolvedFor(GestureActions.VALUE_CHANGE)?.view)
        assertNull(hit?.resolvedFor(GestureActions.PAN))
        assertTrue(hit?.gestureOwners?.single()?.dragReportsValueChange == true)
    }

    @Test
    fun `a checkbox declares value change without treating a drag as the toggle`() {
        val checkBox = CheckBox(context)
        checkBox.isClickable = true
        val parent = FrameLayout(context)
        parent.addView(checkBox)

        val hit = parent.layoutAndFindTarget(checkBox)

        assertSame(checkBox, hit?.resolvedFor(GestureActions.VALUE_CHANGE)?.view)
        assertNull(hit?.resolvedFor(GestureActions.PAN))
        assertFalse(hit?.gestureOwners?.single()?.dragReportsValueChange == true)
    }

    @Test
    fun `a slider inside a scroll view declares pan`() {
        val scrollView = ScrollView(context)
        val slider = SeekBar(context)
        slider.isClickable = false
        scrollView.addView(slider)

        val hit = scrollView.layoutAndFindTarget(slider)

        assertSame(slider, hit?.resolvedFor(GestureActions.PAN)?.view)
    }

    @Test
    fun `nested targets combine ignore flags without suppressing ordinary taps`() {
        val root = FrameLayout(context)
        val group = FrameLayout(context)
        val child = Button(context)
        root.addView(group)
        group.addView(child)
        group.layout(0, 0, 200, 200)
        FrustrationAnalyticsUtils.ignoreFrustrationAnalytics(root, deadClick = false)
        val partial = requireNotNull(root.layoutAndFindTarget(child))
        assertTrue(partial.ampIgnoreRageClick)
        assertFalse(partial.ampIgnoreDeadClick)
        assertFalse(FrustrationAnalyticsUtils.isViewIgnored(child))

        FrustrationAnalyticsUtils.ignoreFrustrationAnalytics(group, rageClick = false)
        FrustrationAnalyticsUtils.ignoreFrustrationAnalytics(child, rageClick = false, deadClick = false)
        val hit = requireNotNull(root.layoutAndFindTarget(child))
        assertTrue(hit.isIgnoredForFrustration)
        assertSame(child, hit.resolvedFor(GestureActions.TOUCH)?.view)
        FrustrationAnalyticsUtils.unignoreView(child)
        assertTrue(FrustrationAnalyticsUtils.isViewIgnored(child))
    }

    @Test
    fun `ignore flags follow the live parent and do not affect siblings`() {
        val parent = FrameLayout(context)
        val child = Button(context)
        FrustrationAnalyticsUtils.ignoreFrustrationAnalytics(parent)
        parent.addView(child)
        assertTrue(requireNotNull(parent.layoutAndFindTarget(child)).isIgnoredForFrustration)
        parent.removeView(child)
        assertFalse(FrustrationAnalyticsUtils.isViewIgnored(child))

        val other = FrameLayout(context)
        other.addView(child)
        other.addView(parent)
        val hit = requireNotNull(other.layoutAndFindTarget(child))
        assertFalse(hit.ampIgnoreDeadClick)
        assertFalse(hit.ampIgnoreRageClick)
    }

    private fun View.layoutAndFindTarget(child: View): ViewTarget? {
        layout(0, 0, 200, 200)
        child.layout(0, 0, 200, 200)
        return findTarget(Pair(20f, 20f), listOf(AndroidViewTargetLocator()), ViewTarget.Type.Clickable, mockk<Logger>(relaxed = true))
    }
}
