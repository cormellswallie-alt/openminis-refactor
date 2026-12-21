package com.openminis.app.service

import org.junit.Assert.assertEquals
import org.junit.Test

class ForegroundDispatchTest {
    private val dispatch = ForegroundDispatch<Any>()
    private val actions = mutableListOf<String>()
    private fun demand(wanted: Boolean, allowed: Boolean = true) {
        dispatch.reconcile(wanted, { actions.add("start"); allowed }, { actions.add("update") }, { actions.add("stop") })
    }

    @Test fun pendingStartIsNotStoppedOrRestartedDuringChatSwitch() {
        demand(true)
        repeat(1000) { demand(false); demand(true) }
        dispatch.promoted(Any())
        demand(true)
        demand(false)
        assertEquals(listOf("start", "update", "stop"), actions)
    }

    @Test fun stopBeforeDeliveryWaitsForPromotion() {
        demand(true)
        demand(false)
        assertEquals(listOf("start"), actions)
        dispatch.promoted(Any())
        demand(false)
        demand(false)
        assertEquals(listOf("start", "stop"), actions)
    }

    @Test fun oldInstanceCannotDetachItsReplacement() {
        val old = Any()
        dispatch.promoted(old)
        demand(false)
        demand(true)
        dispatch.promoted(Any())
        dispatch.detached(old)
        demand(true)
        assertEquals(listOf("stop", "start", "update"), actions)
    }

    @Test fun deniedStartAndFailedPromotionCanBeRetriedOnNextEvent() {
        demand(true, allowed = false)
        demand(true)
        dispatch.failed()
        demand(true)
        dispatch.promoted(Any())
        repeat(1000) { demand(true) }
        assertEquals(3, actions.count { it == "start" })
        assertEquals(1000, actions.count { it == "update" })
    }
}
