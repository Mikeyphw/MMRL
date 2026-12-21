package com.dergoogler.mmrl.operation

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import java.util.UUID
import org.junit.Assert.assertThrows
import org.junit.Test

class ActiveModuleOperationsTest {
    @Test fun duplicateWorkRefusedUntilAuthoritativeReconciliation() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = "test-${UUID.randomUUID()}"
        ActiveModuleOperations.begin(context, id, "install")
        try {
            assertThrows(IllegalStateException::class.java) {
                ActiveModuleOperations.begin(context, id.uppercase(), "action")
            }
            assertThrows(IllegalStateException::class.java) { ActiveModuleOperations.withStableInventory(context) { Unit } }
            // Reconciliation must not clear a live operation.
            ActiveModuleOperations.reconcile(context, emptyList())
            assertThrows(IllegalStateException::class.java) {
                ActiveModuleOperations.begin(context, id, "action")
            }
            ActiveModuleOperations.end(context, id, false)
            assertThrows(IllegalStateException::class.java) {
                ActiveModuleOperations.begin(context, id, "install")
            }
            ActiveModuleOperations.reconcile(context, emptyList())
            ActiveModuleOperations.withStableInventory(context) { Unit }
            ActiveModuleOperations.begin(context, id, "install")
        } finally {
            ActiveModuleOperations.end(context, id, true)
        }
        ActiveModuleOperations.begin(context, id, "action")
        ActiveModuleOperations.end(context, id, true)
    }
}
