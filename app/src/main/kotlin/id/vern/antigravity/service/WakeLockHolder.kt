package id.vern.antigravity.service

import android.content.Context
import android.os.PowerManager
import android.util.Log

import java.util.concurrent.atomic.AtomicInteger

class WakeLockHolder {

    companion object {
        private const val TAG = "WakeLockHolder"
        private const val LOCK_TAG = "id.vern.antigravity:wakelock"
    }

    private var wakeLock: PowerManager.WakeLock? = null
    private val refCount = AtomicInteger(0)

    @Synchronized
    fun acquire(context: Context, timeoutMs: Long = 10 * 60 * 1000L) {
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            if (pm == null) {
                Log.w(TAG, "Failed to acquire WakeLock: PowerManager unavailable")
                return
            }
            if (wakeLock == null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, LOCK_TAG).apply {
                    setReferenceCounted(false)
                }
            }
            wakeLock?.let {
                if (it.isHeld) it.release()
                it.acquire(timeoutMs)
            }
            // ENG-R-18: only count the acquire once the lock is actually
            // held. The counter used to increment first, so a null
            // PowerManager or a failed creation inflated it with no lock
            // behind it.
            val count = refCount.incrementAndGet()
            Log.i(TAG, "Partial WakeLock acquired (timeout=${timeoutMs}ms, active=$count)")
        } catch (e: Exception) {
            Log.w(TAG, "Failed to acquire WakeLock: ${e.message}")
        }
    }

    @Synchronized
    fun release(force: Boolean = false) {
        val remaining = if (force) {
            refCount.set(0)
            0
        } else {
            refCount.updateAndGet { current -> (current - 1).coerceAtLeast(0) }
        }
        if (remaining > 0) {
            Log.i(TAG, "Partial WakeLock retained (active=$remaining)")
            return
        }
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
                Log.i(TAG, "Partial WakeLock released")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Failed to release WakeLock: ${e.message}")
        } finally {
            wakeLock = null
        }
    }

    val isHeld: Boolean
        get() = wakeLock?.isHeld == true
}

