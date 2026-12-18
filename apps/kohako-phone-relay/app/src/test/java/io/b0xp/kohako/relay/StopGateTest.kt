package io.b0xp.kohako.relay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 期待値は仕様 relay-spec.md「中継アプリ」2（端末の停止）から取る:
 * 「止める」と「停止の確認＋実行」は重ならない。止めた後に始まる判定は必ず止めている側を見て実行しない。
 * 判定と実行の最中に押された「止める」は、その実行が終わってから効く（実行を途中で割り込ませない）。
 */
class StopGateTest {
    @Test
    fun `止めた後に始まる判定は停止を見て実行しない`() {
        val gate = StopGate()
        val stopped = AtomicBoolean(false)
        gate.stop { stopped.set(true) }
        var ran = false
        gate.checkAndRun(stopped::get) { s -> if (!s) ran = true }
        assertFalse(ran)
    }

    @Test
    fun `判定の後・実行の前に押された止めるは実行が終わるまで完了しない`() {
        val gate = StopGate()
        val stopped = AtomicBoolean(false)
        val checked = CountDownLatch(1)
        val release = CountDownLatch(1)
        val events = java.util.Collections.synchronizedList(mutableListOf<String>())
        val worker = Thread {
            gate.checkAndRun(stopped::get) { s ->
                events.add("checked:$s")
                checked.countDown()
                release.await(5, TimeUnit.SECONDS)
                if (!s) events.add("ran:stopped=${stopped.get()}")
            }
        }
        worker.start()
        assertTrue(checked.await(5, TimeUnit.SECONDS))
        val stopper = Thread { gate.stop { stopped.set(true); events.add("stopped") } }
        stopper.start()
        stopper.join(300)
        // 実行が終わるまで停止は書き込まれない（実行は止める前の状態で行われる）。
        assertTrue(stopper.isAlive)
        assertFalse(stopped.get())
        release.countDown()
        worker.join(5_000)
        stopper.join(5_000)
        assertEquals(listOf("checked:false", "ran:stopped=false", "stopped"), events.toList())
        // 止めた後の判定は実行しない。
        var ran = false
        gate.checkAndRun(stopped::get) { s -> if (!s) ran = true }
        assertFalse(ran)
    }
}
