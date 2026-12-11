package androidx.fragment.app

import android.content.Context
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class FragmentManagerShimTest {

    private class TestViewFragment : Fragment() {
        override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
            return View(requireContext())
        }
    }

    private class TestDialogFragment : DialogFragment() {
        override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
            return View(requireContext())
        }
    }

    private fun recordingCallbacks(events: MutableList<String>): FragmentManager.FragmentLifecycleCallbacks =
        object : FragmentManager.FragmentLifecycleCallbacks() {
            override fun onFragmentAttached(fm: FragmentManager, f: Fragment, context: Context) {
                events.add("attached:${f.getTag()}")
            }

            override fun onFragmentCreated(fm: FragmentManager, f: Fragment, savedInstanceState: Bundle?) {
                events.add("created:${f.getTag()}")
            }

            override fun onFragmentViewCreated(fm: FragmentManager, f: Fragment, v: View, savedInstanceState: Bundle?) {
                events.add("viewCreated:${f.getTag()}")
            }

            override fun onFragmentStarted(fm: FragmentManager, f: Fragment) {
                events.add("started:${f.getTag()}")
            }

            override fun onFragmentResumed(fm: FragmentManager, f: Fragment) {
                events.add("resumed:${f.getTag()}")
            }

            override fun onFragmentPaused(fm: FragmentManager, f: Fragment) {
                events.add("paused:${f.getTag()}")
            }

            override fun onFragmentStopped(fm: FragmentManager, f: Fragment) {
                events.add("stopped:${f.getTag()}")
            }

            override fun onFragmentViewDestroyed(fm: FragmentManager, f: Fragment) {
                events.add("viewDestroyed:${f.getTag()}")
            }

            override fun onFragmentDestroyed(fm: FragmentManager, f: Fragment) {
                events.add("destroyed:${f.getTag()}")
            }

            override fun onFragmentDetached(fm: FragmentManager, f: Fragment) {
                events.add("detached:${f.getTag()}")
            }
        }

    private fun createActivity(): FragmentActivity {
        return FragmentActivity().apply {
            attach(com.lagradost.desktop.runtime.ContextImpl.create(), null)
        }
    }

    @Test
    fun dialogFragmentShowAndExecutePendingTransactionsFindsFragmentImmediately() {
        java.awt.EventQueue.invokeAndWait {
            val activity = createActivity()
            val fm = activity.getSupportFragmentManager()
            val dialog = TestDialogFragment()
            dialog.setShowsDialog(false)

            assertFalse(fm.executePendingTransactions(), "No pending transactions initially")

            dialog.show(fm, "my-dialog")
            assertNull(fm.findFragmentByTag("my-dialog"), "Queued commit should not have run before executePendingTransactions")

            assertTrue(fm.executePendingTransactions(), "executePendingTransactions should return true when flushing queued commit")
            assertSame(dialog, fm.findFragmentByTag("my-dialog"), "findFragmentByTag should find the dialog immediately")
            assertFalse(fm.executePendingTransactions(), "Subsequent executePendingTransactions should return false when queue is empty")
        }
    }

    @Test
    fun lifecycleCallbacksFireAllTenHooksInOrderForDirectAndRecursiveChildFragments() {
        java.awt.EventQueue.invokeAndWait {
            val activity = createActivity()
            activity.startFragmentHost()
            val fm = activity.getSupportFragmentManager()

            val recursiveEvents = ArrayList<String>()
            val directOnlyEvents = ArrayList<String>()
            val recursiveCb = recordingCallbacks(recursiveEvents)
            val directCb = recordingCallbacks(directOnlyEvents)

            fm.registerFragmentLifecycleCallbacks(recursiveCb, true)
            fm.registerFragmentLifecycleCallbacks(directCb, false)

            val parent = TestViewFragment()
            fm.beginTransaction().add(parent, "parent").commit()
            assertTrue(fm.executePendingTransactions())

            val child = TestViewFragment()
            parent.getChildFragmentManager().beginTransaction().add(child, "child").commit()
            assertTrue(parent.getChildFragmentManager().executePendingTransactions())

            // Remove parent -> tears down child and parent through pause/stop/destroyView/destroy/detach
            fm.beginTransaction().remove(parent).commit()
            assertTrue(fm.executePendingTransactions())

            val expectedParentEvents = listOf(
                "attached:parent",
                "created:parent",
                "viewCreated:parent",
                "started:parent",
                "resumed:parent",
                "paused:parent",
                "stopped:parent",
                "viewDestroyed:parent",
                "destroyed:parent",
                "detached:parent",
            )
            assertEquals(expectedParentEvents, directOnlyEvents, "Non-recursive callback must receive only parent's 10 hooks in order")

            val childEvents = recursiveEvents.filter { it.endsWith(":child") }
            val expectedChildEvents = listOf(
                "attached:child",
                "created:child",
                "viewCreated:child",
                "started:child",
                "resumed:child",
                "paused:child",
                "stopped:child",
                "viewDestroyed:child",
                "destroyed:child",
                "detached:child",
            )
            assertEquals(expectedChildEvents, childEvents, "Recursive callback must receive all 10 child hooks in order")
            assertEquals(expectedParentEvents, recursiveEvents.filter { it.endsWith(":parent") })

            // Unregister and verify no further events are delivered
            recursiveEvents.clear()
            fm.unregisterFragmentLifecycleCallbacks(recursiveCb)
            fm.beginTransaction().add(TestViewFragment(), "after-unregister").commit()
            assertTrue(fm.executePendingTransactions())
            assertTrue(recursiveEvents.isEmpty(), "Unregistered callback must not receive further hooks")
        }
    }
}
