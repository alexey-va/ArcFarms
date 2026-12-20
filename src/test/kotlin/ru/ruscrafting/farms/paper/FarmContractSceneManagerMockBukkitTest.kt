package ru.ruscrafting.farms.paper

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Entity
import org.bukkit.entity.Interaction
import org.bukkit.entity.ItemDisplay
import org.bukkit.entity.TextDisplay
import org.bukkit.entity.Vehicle
import org.bukkit.entity.Villager
import org.bukkit.inventory.ItemStack
import org.mockbukkit.mockbukkit.ServerMock
import org.mockbukkit.mockbukkit.entity.VillagerMock
import org.mockbukkit.mockbukkit.world.WorldMock
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.arc.paper.testing.failOnUnsupportedMockBukkitOperation
import ru.ruscrafting.farms.config.FarmItemDisplayTransform
import ru.ruscrafting.farms.domain.FarmCustomerType
import ru.ruscrafting.farms.paper.fixtures.MockBukkitFarmTextDisplays
import java.util.UUID
import java.util.function.Consumer

class FarmContractSceneManagerMockBukkitTest : FunSpec({
    fun sceneTest(name: String, worldName: String, scenario: (MockBukkitTestRuntime, WorldMock) -> Unit) {
        test(name) {
            failOnUnsupportedMockBukkitOperation {
                MockBukkitTestRuntime.open().use { paper ->
                    val world = ContractSceneWorldMock().apply { this.name = worldName }
                    paper.server.addWorld(world)
                    world.getChunkAt(0, 0).load()
                    scenario(paper, world)
                }
            }
        }
    }

    sceneTest("food delivery hides the stationary cart and restores it afterwards", "sp11") { paper, world ->
        val manager = FarmContractSceneManager(
            paper.createSimplePlugin("FarmContractSceneTest"),
            ArcFarmsDebug({ false }) {},
            MockBukkitFarmTextDisplays,
        )
        val base = FarmContractSceneSpec(
            zoneId = "communal_farm",
            sequence = 9,
            customerType = FarmCustomerType.BAKER,
            customerLocation = Location(world, 2.5, 65.0, 2.5),
            cartLocation = Location(world, 5.5, 65.0, 2.5),
            cartItem = ItemStack(Material.MINECART),
            cartDisplayTransform = FarmItemDisplayTransform.GROUND,
            cartScale = 2.0f,
            loadItem = ItemStack(Material.HAY_BLOCK),
            loadCount = 2,
            loadYOffset = 0.4,
            loadScale = 1.0f,
            viewRange = 1.0f,
            customerLabel = net.kyori.adventure.text.Component.text("Пекарь\nЗапасы пекарни\nПКМ — узнать заказ"),
        )

        fun assertDisplayCart() {
            val scene = world.entities.filter(manager::owns)
            val cart = scene.single { manager.metadata(it)?.role == FarmContractSceneRole.CART } as ItemDisplay
            cart.itemStack.type shouldBe Material.MINECART
            val loads = scene.filter { manager.metadata(it)?.role == FarmContractSceneRole.CART_LOAD }
            loads.map { (it as ItemDisplay).itemStack.type } shouldBe listOf(Material.HAY_BLOCK, Material.HAY_BLOCK)
            val hitbox = scene.single { manager.metadata(it)?.role == FarmContractSceneRole.CART_INTERACTION } as Interaction
            hitbox.isResponsive shouldBe true
            world.entities.filterIsInstance<Vehicle>() shouldBe emptyList()
            scene.filter(Entity::isPersistent) shouldBe emptyList()
        }

        manager.ensure(base)
        assertDisplayCart()
        world.entities.filter(manager::owns).forEach { it.isPersistent = true }
        manager.onChunkLoad(world.getChunkAt(0, 0))
        assertDisplayCart()
        world.entities.filterIsInstance<Villager>().single().canPickupItems shouldBe false
        val customerLabel = world.entities.single {
            manager.metadata(it)?.role == FarmContractSceneRole.CUSTOMER_LABEL
        } as TextDisplay
        PlainTextComponentSerializer.plainText().serialize(requireNotNull(customerLabel.text())) shouldBe
            "Пекарь\nЗапасы пекарни\nПКМ — узнать заказ"
        world.entities.filter(manager::owns).mapNotNull(manager::metadata).map { it.role }
            .shouldContainExactlyInAnyOrder(
                FarmContractSceneRole.CUSTOMER,
                FarmContractSceneRole.CUSTOMER_INTERACTION,
                FarmContractSceneRole.CUSTOMER_LABEL,
                FarmContractSceneRole.CART,
                FarmContractSceneRole.CART_INTERACTION,
                FarmContractSceneRole.CART_LOAD,
                FarmContractSceneRole.CART_LOAD,
            )
        val customerInteraction = world.entities.single {
            manager.metadata(it)?.role == FarmContractSceneRole.CUSTOMER_INTERACTION
        } as Interaction
        customerInteraction.isResponsive shouldBe true
        customerInteraction.interactionWidth shouldBe 1.2f
        customerInteraction.interactionHeight shouldBe 2.0f

        manager.ensure(
            base.copy(
                hiddenRoles = setOf(
                    FarmContractSceneRole.CART,
                    FarmContractSceneRole.CART_INTERACTION,
                    FarmContractSceneRole.CART_LOAD,
                ),
            ),
        )
        val remaining = world.entities.filter(manager::owns)
        remaining.mapNotNull(manager::metadata).map { it.role }.shouldContainExactlyInAnyOrder(
            FarmContractSceneRole.CUSTOMER,
            FarmContractSceneRole.CUSTOMER_INTERACTION,
            FarmContractSceneRole.CUSTOMER_LABEL,
        )

        manager.ensure(base)
        world.entities.filter(manager::owns).size shouldBe 7
        assertDisplayCart()
    }

    sceneTest("enterprise badge is one reconstructible display and disappears at stage zero", "sp12") { paper, world ->
        val manager = FarmContractSceneManager(paper.createSimplePlugin("FarmContractBadgeTest"), ArcFarmsDebug({ false }) {}, MockBukkitFarmTextDisplays)
        val base = FarmContractSceneSpec(
            zoneId = "communal_farm", sequence = 1, customerType = FarmCustomerType.BAKER,
            customerLocation = Location(world, 2.5, 65.0, 2.5), cartLocation = Location(world, 5.5, 65.0, 2.5),
            cartItem = ItemStack(Material.MINECART), cartDisplayTransform = FarmItemDisplayTransform.GROUND, cartScale = 2f,
            loadItem = ItemStack(Material.HAY_BLOCK), loadCount = 0, loadYOffset = 0.4, loadScale = 1f, viewRange = 1f,
            customerLabel = net.kyori.adventure.text.Component.text("Customer"), enterpriseBadgeItem = ItemStack(Material.WHEAT),
        )
        manager.ensure(base)
        world.entities.count { manager.metadata(it)?.role == FarmContractSceneRole.ENTERPRISE_BADGE } shouldBe 1
        world.entities.count { it is ItemDisplay && manager.metadata(it)?.role == FarmContractSceneRole.ENTERPRISE_BADGE } shouldBe 1
        manager.ensure(base)
        world.entities.count { manager.metadata(it)?.role == FarmContractSceneRole.ENTERPRISE_BADGE } shouldBe 1
        manager.ensure(base.copy(enterpriseBadgeItem = null))
        world.entities.count { manager.metadata(it)?.role == FarmContractSceneRole.ENTERPRISE_BADGE } shouldBe 0
        manager.ensure(base.copy(hiddenRoles = setOf(FarmContractSceneRole.CUSTOMER)))
        world.entities.count { manager.metadata(it)?.role == FarmContractSceneRole.ENTERPRISE_BADGE } shouldBe 0
        manager.ensure(base)
        manager.cleanupLoaded("reload")
        world.entities.count(manager::owns) shouldBe 0
    }
})

private class ContractSceneWorldMock : WorldMock() {
    override fun <T : Entity> spawn(location: Location, clazz: Class<T>, consumer: Consumer<in T>?): T {
        if (clazz != Villager::class.java) return super.spawn(location, clazz, consumer)
        val customer = super.spawn(location, ContractVillagerMock::class.java) { consumer?.accept(clazz.cast(it)) }
        return clazz.cast(customer)
    }
}

// MockBukkit instantiates this class via its public (ServerMock, UUID) constructor.
// LivingEntityMock leaves both item pickup methods unimplemented.
internal class ContractVillagerMock(server: ServerMock, uuid: UUID) : VillagerMock(server, uuid) {
    private var pickup = true

    override fun setCanPickupItems(pickup: Boolean) { this.pickup = pickup }
    override fun getCanPickupItems(): Boolean = pickup
}
