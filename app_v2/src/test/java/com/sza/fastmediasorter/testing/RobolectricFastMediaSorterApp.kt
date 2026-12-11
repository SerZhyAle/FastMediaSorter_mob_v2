package com.sza.fastmediasorter.testing

import android.os.Looper
import com.sza.fastmediasorter.FastMediaSorterApp
import kotlinx.coroutines.job
import org.robolectric.Shadows
import org.robolectric.shadows.ShadowStatFs
import timber.log.Timber

/**
 * The application every Robolectric test in `app_v2` runs against, wired once in
 * `src/test/resources/robolectric.properties` rather than per class.
 *
 * S2750: on API 26..32 `ContextCompat.registerReceiver(.., RECEIVER_NOT_EXPORTED)` has no platform
 * flag to pass, so androidx.core emulates a non-exported receiver by registering it behind the
 * signature permission `<applicationId>.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION` and refuses to
 * proceed unless the app already holds it. The manifest declares and uses it, but Robolectric grants
 * no manifest permission on its own, so every test pinned below SDK 33 died in
 * `FastMediaSorterApp.onCreate` before its first assertion. Granting it here keeps the real startup
 * graph and the real receiver registration under test - the alternatives were to skip the watcher in
 * tests or to change how the app registers on device, and both hide what they claim to check.
 */
class RobolectricFastMediaSorterApp : FastMediaSorterApp() {

    override fun onCreate() {
        Shadows.shadowOf(this).grantPermissions(packageName + DYNAMIC_RECEIVER_PERMISSION_SUFFIX)
        registerFreeStorage()
        super.onCreate()
        stopStartUpWork()
    }

    /**
     * S5465: `FastMediaSorterApp.onCreate` stops after its storage-full probe when the data partition
     * is below the gate's floor, and Robolectric's StatFs reports zero blocks for any path nobody
     * registered. Every test app therefore looked full, skipped the rest of start-up and left
     * `FastMediaSorterApp.appContext` unset. Reporting free space keeps the real start-up graph under
     * test while the gate itself still runs.
     */
    private fun registerFreeStorage() {
        ShadowStatFs.registerStats(filesDir, EMULATED_TOTAL_BLOCKS, EMULATED_FREE_BLOCKS, EMULATED_FREE_BLOCKS)
    }

    /**
     * S4072: cancelling the scopes stops new emissions, but a collector already running on an IO
     * thread would still read the Context Robolectric is about to reset, and the next test's runTest
     * reports that throw as its own. Waiting closes that window.
     */
    override fun onTerminate() {
        super.onTerminate()
        val jobs = backgroundScopes.map { it.coroutineContext.job }
        if (!awaitOnMainLooper { jobs.all { it.isCompleted } }) {
            Timber.w("RobolectricFastMediaSorterApp: app scopes still busy at teardown")
        }
    }

    /**
     * S5233: kotlinx-coroutines-test throws when `Dispatchers.Main` is read while `setMain` writes
     * it, and start-up collectors read Main from IO threads on their first settings emission, which
     * can land during a test's `@Before`. Only the children are cancelled, because a test may still
     * launch on these scopes. They are re-read on every pass, because a start-up coroutine that is
     * still running may launch the next one.
     */
    private fun stopStartUpWork() {
        val stopped = awaitOnMainLooper {
            val running = backgroundScopes.flatMap { it.coroutineContext.job.children.toList() }
            running.forEach { it.cancel() }
            running.isEmpty()
        }
        if (!stopped) {
            Timber.w("RobolectricFastMediaSorterApp: start-up work still busy before the test")
        }
    }

    /**
     * The main looper is idled while waiting because some coroutines finish their cancellation
     * through a Main dispatch, and the callers run on the main thread - a plain blocking join would
     * hold every test for the whole timeout.
     */
    private fun awaitOnMainLooper(isDone: () -> Boolean): Boolean {
        val mainLooper = Shadows.shadowOf(Looper.getMainLooper())
        val deadline = System.nanoTime() + SCOPE_JOIN_TIMEOUT_NANOS
        var done = isDone()
        while (!done && System.nanoTime() < deadline) {
            mainLooper.idle()
            Thread.sleep(SCOPE_POLL_INTERVAL_MS)
            done = isDone()
        }
        return done
    }

    private companion object {
        const val DYNAMIC_RECEIVER_PERMISSION_SUFFIX = ".DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION"
        const val SCOPE_JOIN_TIMEOUT_NANOS = 2_000_000_000L
        const val SCOPE_POLL_INTERVAL_MS = 5L

        // ShadowStatFs blocks are 4 KiB: a 4 GiB partition with 2 GiB free.
        const val EMULATED_TOTAL_BLOCKS = 1_048_576
        const val EMULATED_FREE_BLOCKS = 524_288
    }
}
