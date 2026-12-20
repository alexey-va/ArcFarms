package ru.ruscrafting.farms.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.bukkit.plugin.Plugin
import ru.arc.core.Tasks
import ru.arc.core.TestTaskScheduler
import ru.arc.redis.network.RedisRequestReplyChannel
import ru.ruscrafting.farms.config.ArcFarmsConfig
import ru.ruscrafting.farms.config.NetworkSettings
import ru.ruscrafting.farms.network.ArcFarmsNetworkRepository
import ru.ruscrafting.farms.network.NetworkEvent
import ru.ruscrafting.farms.network.NetworkSignal

class ArcFarmsNetworkServiceTest : FunSpec({
    test("a queued probe is acknowledged only while its origin and receiving service are still active") {
        val scheduler = TestTaskScheduler()
        val listener = slot<(NetworkEvent, String) -> Unit>()
        val replies = mutableListOf<NetworkEvent>()
        val channel = mockk<RedisRequestReplyChannel<NetworkEvent>>(relaxUnitFun = true)
        every { channel.publish(capture(replies)) } returns Unit
        val repository = mockk<ArcFarmsNetworkRepository>()
        every { repository.openEvents(any(), any(), any(), capture(listener)) } returns channel
        var policy = NetworkSettings(
            enabled = true, allowedOrigins = setOf("spawn", "survival"), playerAnnouncementsEnabled = false,
            workdayEnabled = false, nodeProbeEnabled = true, travelTicketSeconds = 15,
        )
        val settings = mockk<ArcFarmsConfig>()
        every { settings.network } answers { policy }
        every { settings.serverId } returns "spawn"
        val plugin = mockk<Plugin>(relaxed = true)
        val now = 123456789L
        fun probe() = NetworkEvent.create(NetworkSignal.NODE_PROBE, nowMs = now)
        val service = ArcFarmsNetworkService(plugin, { settings }, mockk(), repository, mockk(), clock = { now })

        Tasks.withScheduler(scheduler) {
            service.start()
            try {
                val current = probe()
                listener.captured(current, "survival")
                replies.size shouldBe 0
                scheduler.executeImmediate()
                replies.single().signal shouldBe NetworkSignal.NODE_ACK
                replies.single().replyTo shouldBe current.eventId

                val original = policy
                listener.captured(probe(), "survival")
                policy = original.copy(allowedOrigins = setOf("spawn"))
                scheduler.executeImmediate()
                replies.size shouldBe 1

                policy = original
                listener.captured(probe(), "survival")
            } finally {
                service.close()
            }
            scheduler.executeImmediate()
            replies.size shouldBe 1
            scheduler.pendingCount() shouldBe 0
            scheduler.timerCount() shouldBe 0
        }
    }
})
