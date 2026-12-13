package xyz.wraithnet.phantom.service

import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import xyz.wraithnet.phantom.BuildConfig
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(AndroidJUnit4::class)
class SingBoxOrphanAndroidTest {
    @Test fun orphanRetiresWhileNativeStartupExecutorIsBlocked() {
        assumeTrue(BuildConfig.DEBUG)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val processName = "${context.packageName}:singbox"
        val activity = context.getSystemService(ActivityManager::class.java)
        fun alive(pid: Int) = activity.runningAppProcesses.orEmpty().any {
            it.pid == pid && it.processName == processName
        }
        context.startService(Intent(context, PhantomVpnService::class.java)
            .setAction(PhantomVpnService.ACTION_STOP))
        val idleDeadline = SystemClock.elapsedRealtime() + 8_000L
        while (SystemClock.elapsedRealtime() < idleDeadline &&
            activity.runningAppProcesses.orEmpty().any {
                it.processName in setOf(processName, "${context.packageName}:xray", "${context.packageName}:xray_handover")
            }) Thread.sleep(80)
        assertTrue("Previous test retained native ownership", activity.runningAppProcesses.orEmpty().none {
            it.processName in setOf(processName, "${context.packageName}:xray", "${context.packageName}:xray_handover")
        })
        // A foreground coordinator permits the started native-service lease,
        // but this test deliberately owns only its private Binder connection.
        context.startForegroundService(Intent(context, PhantomVpnService::class.java)
            .setAction(PhantomVpnService.ACTION_QUERY))
        val session = UUID.randomUUID().toString()
        val raw = "tuic://00000000-0000-0000-0000-000000000001:fixture@127.0.0.1:9?sni=localhost"
        val reference = VpnProfileSnapshotStore.save(context, raw)
        val connected = CountDownLatch(1)
        val starting = CountDownLatch(1)
        val remote = AtomicReference<Messenger>()
        val workerPid = AtomicInteger(-1)
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                remote.set(Messenger(binder)); connected.countDown()
            }
            override fun onServiceDisconnected(name: ComponentName) = Unit
        }
        var bound = false
        try {
            context.startService(Intent(context, SingBoxWorkerService::class.java)
                .setAction(SingBoxWorkerService.ACTION_LEASE)
                .putExtra(SingBoxWorkerService.KEY_SESSION, session))
            bound = context.bindService(Intent(context, SingBoxWorkerService::class.java),
                connection, Context.BIND_AUTO_CREATE)
            assertTrue(bound && connected.await(6, TimeUnit.SECONDS))
            remote.get().send(Message.obtain(null, SingBoxWorkerService.MSG_START).apply {
                data = Bundle().apply {
                    putString(SingBoxWorkerService.KEY_SESSION, session)
                    putString(SingBoxWorkerService.KEY_PROFILE_REF, reference)
                    putString(SingBoxWorkerService.KEY_BRIDGE_PASSWORD, "orphan-fixture")
                    putLong(SingBoxWorkerService.KEY_TEST_START_DELAY_MS, 60_000L)
                }
                replyTo = Messenger(object : Handler(Looper.getMainLooper()) {
                    override fun handleMessage(message: Message) {
                        if (message.what == SingBoxWorkerService.MSG_STARTING) {
                            workerPid.set(message.arg2); starting.countDown()
                        }
                    }
                })
            })
            assertTrue("Owned worker did not enter the deliberate startup stall",
                starting.await(6, TimeUnit.SECONDS))
            val pid = workerPid.get()
            assertTrue(pid > 0 && pid != Process.myPid() && alive(pid))
            val began = SystemClock.elapsedRealtime()
            // No STOP or RELEASE: exercise exactly the orphan timer branch.
            context.unbindService(connection)
            bound = false
            while (alive(pid) && SystemClock.elapsedRealtime() - began < 19_000L) Thread.sleep(80)
            assertFalse("Orphan cleanup queued behind a 60-second native startup", alive(pid))
            assertTrue("The 15-second reconnect grace was skipped", SystemClock.elapsedRealtime() - began >= 14_000L)
        } finally {
            if (bound) runCatching { context.unbindService(connection) }
            if (workerPid.get() > 0 && alive(workerPid.get())) Process.killProcess(workerPid.get())
            context.startService(Intent(context, PhantomVpnService::class.java).setAction(PhantomVpnService.ACTION_STOP))
        }
    }
}
