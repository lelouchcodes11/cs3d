package com.lagradost.desktop.runtime

import android.content.DialogInterface
import android.view.Window
import com.lagradost.desktop.runtime.ui.AlertController
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AlertControllerTest {
    private class RecordingDialog : DialogInterface {
        var dismissCount = 0
        var cancelCount = 0
        override fun dismiss() { dismissCount++ }
        override fun cancel() { cancelCount++ }
    }

    private fun newController(dialog: RecordingDialog): AlertController {
        val context = ContextImpl.create()
        return AlertController(context, dialog, Window(context))
    }

    @Test
    fun clickButtonStillDismissesWhenListenerThrows() {
        val dialog = RecordingDialog()
        val controller = newController(dialog)
        controller.setButton(
            DialogInterface.BUTTON_POSITIVE,
            "OK",
            DialogInterface.OnClickListener { _, _ -> throw IllegalStateException("boom") },
            null,
        )

        assertFailsWith<IllegalStateException> {
            controller.clickButton(DialogInterface.BUTTON_POSITIVE)
        }
        assertEquals(1, dialog.dismissCount, "dialog.dismiss() must run even if button listener throws")
    }

    @Test
    fun clickNeutralButtonStillDismissesWhenListenerThrows() {
        val dialog = RecordingDialog()
        val controller = newController(dialog)
        controller.setButton(
            DialogInterface.BUTTON_NEUTRAL,
            "Later",
            DialogInterface.OnClickListener { _, _ -> throw RuntimeException("neutral boom") },
            null,
        )

        assertFailsWith<RuntimeException> {
            controller.clickButton(DialogInterface.BUTTON_NEUTRAL)
        }
        assertEquals(1, dialog.dismissCount, "dialog.dismiss() must run even if neutral button listener throws")
    }

    @Test
    fun plainListClickItemStillDismissesWhenListenerThrows() {
        val dialog = RecordingDialog()
        val controller = newController(dialog)
        val params = AlertController.AlertParams(ContextImpl.create()).apply {
            mItems = arrayOf("One", "Two")
            mOnClickListener = DialogInterface.OnClickListener { _, _ -> throw IllegalArgumentException("item boom") }
        }
        controller.setList(params)

        assertFailsWith<IllegalArgumentException> {
            controller.clickItem(0)
        }
        assertEquals(1, dialog.dismissCount, "plain-list clickItem must dismiss dialog even if listener throws")
    }

    @Test
    fun singleChoiceClickItemDoesNotDismissDialog() {
        val dialog = RecordingDialog()
        val controller = newController(dialog)
        val picked = mutableListOf<Int>()
        val params = AlertController.AlertParams(ContextImpl.create()).apply {
            mItems = arrayOf("A", "B")
            mIsSingleChoice = true
            mOnClickListener = DialogInterface.OnClickListener { _, which -> picked.add(which) }
        }
        controller.setList(params)

        controller.clickItem(1)
        assertEquals(listOf(1), picked)
        assertEquals(0, dialog.dismissCount, "single-choice item click must keep dialog open")
    }
}
