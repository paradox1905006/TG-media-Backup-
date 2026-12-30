package com.dparadox.tgbackup.worker

import kotlinx.coroutines.sync.Mutex

/**
 * Shared mutual exclusion for every worker that mutates backup state
 * (sync/upload, restore/download, bot migration, DB snapshot push).
 *
 * Before this, each worker had its own WorkManager unique name and they
 * could all run at once: a periodic sync racing a manual sync produced
 * duplicate uploads/topics, and a sync running during bot migration kept
 * uploading with the old bot while migration rewrote history underneath it.
 *
 * Every mutating worker now tryLock()s [mutex] at the start of doWork()
 * and returns Result.retry() if another mutating worker is already
 * running, so runs serialize instead of interleaving. The lock is
 * in-process, which matches WorkManager's default single-process setup.
 *
 * [UNIQUE_WORK_NAME] is the shared unique-work name schedulers should use
 * for one-time mutating work so WorkManager itself also serializes the
 * queue (defense in depth alongside the mutex).
 */
object WorkerLocks {
    const val UNIQUE_WORK_NAME = "tg_mutating_work"

    val mutex = Mutex()
}
