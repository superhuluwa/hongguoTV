// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class AppServiceRouterTest {
    private val primary = AppServiceEndpoints.PRIMARY
    private val backup = AppServiceEndpoints.BACKUP

    @Test
    fun primaryFailureRetriesBackupAndSharesSelectionWithFollowingRequests() {
        val changes = mutableListOf<AppServiceRouter.Selection>()
        val router = AppServiceRouter { changes += it }
        val requests = mutableListOf<String>()
        val result = router.execute { endpoint ->
            requests += endpoint
            if (endpoint == primary) throw IOException("主入口不可达")
            "更新信息"
        }
        router.execute { endpoint -> requests += endpoint }
        assertEquals("更新信息", result)
        assertEquals(listOf(primary, backup, backup), requests)
        assertEquals(listOf(backup), changes.map { it.endpoint })
    }

    @Test
    fun cachedBackupStartsDirectlyWithoutWaitingForPrimary() {
        val router = AppServiceRouter(backup)
        val requests = mutableListOf<String>()
        router.execute { endpoint -> requests += endpoint }
        assertEquals(listOf(backup), requests)
    }

    @Test
    fun bothFailuresKeepBackupAndPreserveOriginalFailure() {
        val router = AppServiceRouter()
        val failure = assertThrows(IOException::class.java) {
            router.execute<Unit> { endpoint -> throw IOException(endpoint) }
        }
        assertEquals(backup, router.snapshot().endpoint)
        assertEquals(backup, failure.message)
        assertEquals(primary, failure.suppressed.single().message)
    }

    @Test
    fun backupFailureCanRecoverPrimaryImmediately() {
        val router = AppServiceRouter(backup)
        val requests = mutableListOf<String>()
        router.execute { endpoint ->
            requests += endpoint
            if (endpoint == backup) throw IOException("备用入口不可达")
            "心跳成功"
        }
        assertEquals(listOf(backup, primary), requests)
        assertEquals(primary, router.snapshot().endpoint)
    }

    @Test
    fun businessAndStorageFailuresDoNotSwitchService() {
        val router = AppServiceRouter()
        val requests = mutableListOf<String>()
        assertThrows(IllegalStateException::class.java) {
            router.execute<Unit> { endpoint ->
                requests += endpoint
                throw IllegalStateException("磁盘空间不足")
            }
        }
        assertEquals(listOf(primary), requests)
        assertEquals(primary, router.snapshot().endpoint)
    }

    @Test
    fun delayedBackupSuccessCannotUndoNewerPrimaryRecovery() {
        val router = AppServiceRouter()
        router.execute { endpoint ->
            if (endpoint == primary) throw IOException("主入口不可达")
            assertTrue(router.recoverPrimary(router.snapshot()))
            "延迟返回的备用响应"
        }
        assertEquals(primary, router.snapshot().endpoint)
    }

    @Test
    fun delayedPrimaryFailureUsesNewRecoveryDecision() {
        val router = AppServiceRouter()
        val requests = mutableListOf<String>()
        router.execute { endpoint ->
            requests += endpoint
            if (requests.size == 1) {
                // 模拟另一个请求先换到备用，健康探测又完成主入口恢复。
                router.execute { nested ->
                    if (nested == primary) throw IOException("另一个请求失败")
                    "备用成功"
                }
                assertTrue(router.recoverPrimary(router.snapshot()))
                throw IOException("恢复之前发出的请求超时")
            }
            "主入口成功"
        }
        assertEquals(listOf(primary, primary), requests)
        assertEquals(primary, router.snapshot().endpoint)
    }

    @Test
    fun expiredProbeCannotRecoverAnotherBackupGeneration() {
        val router = AppServiceRouter(backup)
        val oldProbe = router.snapshot()
        assertTrue(router.recoverPrimary(oldProbe))
        router.execute { endpoint ->
            if (endpoint == primary) throw IOException("主入口再次故障")
            "备用成功"
        }
        assertFalse(router.recoverPrimary(oldProbe))
        assertEquals(backup, router.snapshot().endpoint)
    }

    @Test
    fun rewrittenDownloadKeepsVariantTaskAndEncodedQuery() {
        val path = "/api/v1/releases/1428/apk?variant=android5&task_id=428&extra=a%2Bb"
        assertTrue(AppServiceEndpoints.isManagedDownload(primary + path))
        assertEquals(backup + path, AppServiceEndpoints.urlAt(primary + path, backup))
        assertEquals(primary + path, AppServiceEndpoints.urlAt(backup + path, primary))
        assertFalse(AppServiceEndpoints.isManagedDownload("https://cdn.example.com" + path))
        assertFalse(AppServiceEndpoints.isManagedDownload(primary + "/healthz"))
    }
}
