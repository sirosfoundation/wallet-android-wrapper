package org.siros.wwwallet

import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class DcApiCoordinatorTest {
    @Test
    fun `only one request can be claimed and completed`() {
        val coordinator = DcApiCoordinator()
        val request = Intent()
        val result = Intent()
        val id = coordinator.begin(request)!!
        var delivered: Intent? = null

        assertNull(coordinator.begin(Intent()))
        assertTrue(coordinator.attach(id) { delivered = it })
        assertNull(coordinator.claim("wrong-id"))
        assertSame(request, coordinator.claim(id))
        assertNull(coordinator.claim(id))
        coordinator.complete("wrong-id", Intent())
        assertNull(delivered)
        coordinator.complete(id, result)
        assertSame(result, delivered)
        assertNotNull(coordinator.begin(Intent()))
    }

    @Test
    fun `result survives activity recreation`() {
        val coordinator = DcApiCoordinator()
        val id = coordinator.begin(Intent())!!
        val result = Intent()
        var delivered: Intent? = null

        assertTrue(coordinator.attach(id) { error("Detached receiver was invoked") })
        assertNotNull(coordinator.claim(id))
        coordinator.detach(id)
        coordinator.complete(id, result)
        assertTrue(coordinator.attach(id) { delivered = it })
        assertSame(result, delivered)
        assertFalse(coordinator.attach(id) {})
    }

    @Test
    fun `abandoned claimed request prevents late response reaching a new caller`() {
        val coordinator = DcApiCoordinator()
        val id = coordinator.begin(Intent())!!
        assertTrue(coordinator.attach(id) { error("Abandoned receiver was invoked") })
        assertNotNull(coordinator.claim(id))
        coordinator.abandon(id)

        assertNull(coordinator.begin(Intent()))
        assertFalse(coordinator.attach(id) {})
        coordinator.complete(id, Intent())
        assertNotNull(coordinator.begin(Intent()))
    }

    @Test
    fun `abandoning an unclaimed request allows another request`() {
        val coordinator = DcApiCoordinator()
        val id = coordinator.begin(Intent())!!
        coordinator.abandon(id)

        assertNull(coordinator.claim(id))
        assertNotNull(coordinator.begin(Intent()))
    }
}
