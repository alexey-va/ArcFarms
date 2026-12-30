package ru.ruscrafting.farms.paper.mine.working

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.bukkit.GameMode
import org.bukkit.Input
import org.bukkit.Location
import org.bukkit.Material
import org.bukkit.entity.Minecart
import org.bukkit.entity.Player
import org.bukkit.util.Vector
import ru.arc.paper.display.PacketBlockDisplay
import ru.arc.paper.testing.MockBukkitTestRuntime
import ru.ruscrafting.farms.domain.*
import ru.ruscrafting.farms.domain.worksite.WorksitePosition
import ru.ruscrafting.farms.paper.CuboidActivityRegion
import ru.ruscrafting.farms.config.CuboidBounds
import ru.ruscrafting.farms.paper.mine.MineRuntime
import ru.ruscrafting.farms.paper.mine.immediateMinePort
import ru.ruscrafting.farms.paper.mine.mineV2Settings
import ru.ruscrafting.farms.paper.worksite.scene.WorksitePreparedScene
import java.util.concurrent.CompletableFuture

class MineDriveControllerMockBukkitTest : FunSpec({
    for (outcome in listOf("saved", "failed", "stale")) {
        test("excavation buffer requires durable permission and handles $outcome completion") {
            val paper = MockBukkitTestRuntime.open()
            try {
                val f = driveFixture(paper)
                f.tick()
                f.controller.busy(f.runtime.settings.id) shouldBe true
                f.runtime.state.incident!!.working!!.drive!!.prepared.isNotEmpty() shouldBe true
                f.runtime.state.incident!!.working!!.drive!!.carved.isEmpty() shouldBe true
                verify(exactly=0) { f.world.project(any(), any(), any()) }
                f.cart.velocity shouldBe Vector()
                if (outcome == "stale") f.runtime.state = f.runtime.state.copy(sequence=99)
                if (outcome == "failed") f.saves.first().completeExceptionally(IllegalStateException("disk full"))
                else f.saves.first().complete(Unit)
                f.controller.busy(f.runtime.settings.id) shouldBe false
                // A completed write authorizes excavation, but does not remove distant blocks itself.
                verify(exactly=0) { f.world.project(any(), any(), any()) }
                f.tick()
                if (outcome == "saved") {
                    f.runtime.state.incident!!.working!!.drive!!.carved.isNotEmpty() shouldBe true
                    (f.cart.velocity.length() > 0) shouldBe true
                } else {
                    f.runtime.state.incident!!.working!!.drive!!.carved.isEmpty() shouldBe true
                    f.cart.velocity shouldBe Vector()
                    if (outcome == "failed") {
                        f.saves.size shouldBe 1
                        f.controller.cleanup(f.runtime.settings.id)
                        f.tick()
                    }
                    f.saves.size shouldBe 2
                    f.saves.last().complete(Unit)
                    f.tick()
                    f.runtime.state.incident!!.working!!.drive!!.carved.isNotEmpty() shouldBe true
                    (f.cart.velocity.length() > 0) shouldBe true
                }
            } finally { paper.close() }
        }
    }
    test("an unmounted drive reuses preparation until progress changes and saves at the checkpoint deadline") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val f = driveFixture(paper)
            every { f.cart.passengers } returns emptyList()
            f.tick()
            f.saves.single().complete(Unit)

            val initial = f.runtime.state.incident!!.working!!.drive!!
            initial.prepared shouldBe MineDriveMotion.excavationCells(f.scene.plan.placement)
            val observedCells = TraversalCountingCells(initial.prepared)
            val idle = initial.copy(prepared = observedCells)
            f.replaceDrive(idle)
            f.tick()
            val idleTraversals = observedCells.traversals
            repeat(3) { f.tick() }
            observedCells.traversals shouldBe idleTraversals
            f.saves.size shouldBe 1

            f.replaceDrive(idle.copy(heading = 90f))
            f.tick()
            val pendingTraversals = observedCells.traversals
            repeat(4) { f.tick() }
            observedCells.traversals shouldBe pendingTraversals
            f.saves.size shouldBe 1

            f.tick()
            f.saves.size shouldBe 2
            f.runtime.state.incident!!.working!!.drive!!.heading shouldBe 90f
            f.saves.last().complete(Unit)
            f.tick()
            f.saves.size shouldBe 2

            f.controller.cleanup(f.runtime.settings.id)
            f.tick()
            f.saves.size shouldBe 3
            verify(exactly = 0) { f.world.project(any(), any(), any()) }
        } finally { paper.close() }
    }
    for(outcome in listOf("saved","failed","stale")) {
        test("cassette consumption waits for its durable service fence - $outcome") {
            val paper=MockBukkitTestRuntime.open()
            try {
                val f=driveFixture(paper,type=MineIncidentType.RAIL_EXTENSION,prepared=true)
                val current=f.runtime.state.incident!!.working!!
                val rail=MineRailProgress(service=MineRailService(0,MineRailServiceKind.CASSETTE,1))
                f.runtime.state=f.runtime.state.copy(incident=f.runtime.state.incident!!.copy(
                    working=current.copy(drive=current.drive!!.copy(rail=rail))))
                var consumed=false
                f.controller.service(f.runtime,MineRailProgression.finishService(rail)) { consumed=true } shouldBe true
                consumed shouldBe false
                if(outcome=="stale") f.controller.cleanup(f.runtime.settings.id)
                if(outcome=="failed") f.saves.single().completeExceptionally(IllegalStateException("disk full"))
                else f.saves.single().complete(Unit)
                consumed shouldBe (outcome=="saved")
            } finally { paper.close() }
        }
    }
    test("rail machine drives through former bedrock ribs and pauses only for selected maintenance") {
        val paper=MockBukkitTestRuntime.open()
        try {
            val f=driveFixture(paper,type=MineIncidentType.RAIL_EXTENSION)
            f.tick();f.saves.first().complete(Unit)
            var stops=0
            repeat(235) {
                f.tick()
                f.saves.filterNot { it.isDone }.toList().forEach { it.complete(Unit) }
                val work=f.runtime.state.incident!!.working!!
                val rail=work.drive!!.rail
                if(rail?.service!=null) {
                    f.cart.velocity shouldBe Vector()
                    f.controller.service(f.runtime,MineRailProgression.finishService(rail)) shouldBe true
                    f.tick()
                    f.cart.velocity shouldBe Vector()
                    f.saves.filterNot { it.isDone }.toList().forEach { it.complete(Unit) }
                    stops++
                } else (f.cart.velocity.z>0) shouldBe true
                f.at.add(f.cart.velocity)
            }
            (f.at.z>27) shouldBe true
            val rail=f.runtime.state.incident!!.working!!.drive!!.rail!!
            rail.validate(MineDriveLayout.MAX_RAIL_CELLS,10)
            (rail.route.size>25) shouldBe true
            (stops<=2) shouldBe true
            f.scene.plan.blocks.values.none { it.contains("bedrock") } shouldBe true
        } finally { paper.close() }
    }
    test("rail goal waits for a continuous route and durable final projection") {
        val paper=MockBukkitTestRuntime.open()
        try {
            val f=driveFixture(paper,type=MineIncidentType.RAIL_EXTENSION,startForward=47,prepared=true)
            val work=f.runtime.state.incident!!.working!!
            val rails=MineRailProgress(route=(0..47).map { MineDriveLayout.id(0,it) },serviced=setOf(0,1,2))
            f.runtime.state=f.runtime.state.copy(incident=f.runtime.state.incident!!.copy(working=work.copy(
                drive=work.drive!!.copy(checkpoint=MineDriveLayout.id(0,47),rail=rails))))
            var reached=0
            f.controller.tick(f.runtime,f.scene,1000,{true}) { _,_->reached++ }
            reached shouldBe 0
            f.controller.busy(f.runtime.settings.id) shouldBe true
            f.saves.last().complete(Unit)
            f.controller.tick(f.runtime,f.scene,1050,{true}) { _,_->reached++ }
            reached shouldBe 1
            f.runtime.state.incident!!.working!!.drive!!.rail!!.finished shouldBe true
            verify(exactly=1) { f.rigs.release(f.player) }
        } finally { paper.close() }
    }
    test("geometry 9 saved rail progress keeps the old route and completion cadence") {
        val paper=MockBukkitTestRuntime.open()
        try {
            val f=driveFixture(paper,type=MineIncidentType.RAIL_EXTENSION,startForward=40,prepared=true,geometryVersion=9)
            val work=f.runtime.state.incident!!.working!!
            val rails=MineRailProgress(route=(0..40).map { MineDriveLayout.id(0,it,9) },serviced=setOf(0,1))
            f.runtime.state=f.runtime.state.copy(incident=f.runtime.state.incident!!.copy(working=work.copy(
                drive=work.drive!!.copy(checkpoint=MineDriveLayout.id(0,40,9),rail=rails))))
            var reached=0
            f.controller.tick(f.runtime,f.scene,1000,{true}) { _,_->reached++ }
            reached shouldBe 0
            f.controller.busy(f.runtime.settings.id) shouldBe true
            f.saves.last().complete(Unit)
            f.controller.tick(f.runtime,f.scene,1050,{true}) { _,_->reached++ }
            reached shouldBe 1
            f.runtime.state.incident!!.working!!.drive!!.rail!!.finished shouldBe true
            MineDriveLayout.length(MineIncidentType.RAIL_EXTENSION, f.runtime.state.incident!!.working!!.placement) shouldBe MineDriveLayout.LENGTH
            (MineDriveLayout.id(0,49,9) in MineDriveMotion.excavationCells(f.runtime.state.incident!!.working!!.placement,true)) shouldBe false
        } finally { paper.close() }
    }
    test("geometry 10 rail cutter clears both side blocks around a sleeper repair point") {
        val paper=MockBukkitTestRuntime.open()
        try {
            val f=driveFixture(paper,type=MineIncidentType.RAIL_EXTENSION,startForward=23,prepared=true)
            val working=f.runtime.state.incident!!.working!!
            val placement=working.placement
            // Skip the first deterministic service point so this tick reaches
            // the cutter and exercises the side clearance itself.
            f.runtime.state=f.runtime.state.copy(incident=f.runtime.state.incident!!.copy(
                working=working.copy(drive=working.drive!!.copy(rail=MineRailProgress(serviced=setOf(0))))))
            for (side in listOf(-2,2)) for (up in 1..3) {
                val position=MineDriveLayout.position(placement,MineDriveLayout.id(side,24,10),up)
                f.at.world.getBlockAt(position.x,position.y,position.z).type=Material.STONE
            }
            f.tick()
            for (side in listOf(-2,2)) for (up in 1..3) {
                val position=MineDriveLayout.position(placement,MineDriveLayout.id(side,24,10),up)
                f.at.world.getBlockAt(position.x,position.y,position.z).type shouldBe Material.AIR
            }
            (f.cart.velocity.z>0) shouldBe true
        } finally { paper.close() }
    }
    test("stationary drive skips repeated display work but refreshes on boarding, repair and movement") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val owner = MineDriveRig(paper.createSimplePlugin("DriveRenderTest"))
            val at = Location(paper.server.addSimpleWorld("render"), 2.0, 64.0, 3.0)
            val cart = mockk<Minecart>()
            every { cart.location } answers { at.clone() }
            every { cart.passengers } returns emptyList()
            val display = mockk<PacketBlockDisplay>(relaxed = true)
            val rig = MineDriveRig.Rig(cart, listOf(display), 0f)
            repeat(20) { owner.render(rig, false) }
            verify(exactly = 1) { display.isGlowing = true }
            every { cart.passengers } returns listOf(paper.server.addPlayer("Driver"))
            owner.render(rig, false)
            verify(exactly = 1) { display.isGlowing = false }
            every { cart.passengers } returns emptyList()
            rig.maintenance = true
            owner.render(rig, false)
            verify(exactly = 1) { display.isGlowing = true }
            rig.maintenance = false
            owner.render(rig, false)
            at.add(1.0, 0.0, 0.0)
            owner.render(rig, false)
            owner.render(rig, true)
            verify(exactly = 4) { display.isGlowing = true }
        } finally { paper.close() }
    }

    test("manual service directs a miner to each pry and reserves insertion for the cassette carrier") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val f = driveFixture(paper, type = MineIncidentType.RAIL_EXTENSION, prepared = true)
            val equipment = mockk<MineWorkingEquipment>()
            val service = MineRailDriveService(paper.createSimplePlugin("DriveGuideTest"), equipment,
                mockk(relaxed = true), f.controller, immediateMinePort())
            f.controller.driver(f.runtime.settings.id) shouldBe f.player
            every { f.cart.passengers } returns emptyList()
            f.controller.driver(f.runtime.settings.id) shouldBe null
            for (step in 0..2) {
                val jam = MineRailService(0, MineRailServiceKind.JAM, step)
                service.guidance(f.runtime, f.player, jam) shouldBe MineDriveCue("rail-pry", done = step)
            }
            val cassette = MineRailService(1, MineRailServiceKind.CASSETTE)
            service.guidance(f.runtime, f.player, cassette).key shouldBe "rail-take"
            every { equipment.has(f.runtime, f.player, "rail_cassette") } returns false
            service.guidance(f.runtime, f.player, cassette.copy(step = 1)) shouldBe MineDriveCue("rail-wait")
            every { equipment.has(f.runtime, f.player, "rail_cassette") } returns true
            service.guidance(f.runtime, f.player, cassette.copy(step = 1)).key shouldBe "rail-cassette-carried"
        } finally { paper.close() }
    }

    test("rail maintenance owns the carrier until repair is committed") {
        val paper=MockBukkitTestRuntime.open()
        try {
            val f=driveFixture(paper,type=MineIncidentType.RAIL_EXTENSION,prepared=true)
            val working=f.runtime.state.incident!!.working!!
            val service=MineRailService(0,MineRailServiceKind.JAM)
            f.runtime.state=f.runtime.state.copy(incident=f.runtime.state.incident!!.copy(
                working=working.copy(drive=working.drive!!.copy(rail=MineRailProgress(service=service)))))
            f.controller.mount(f.runtime,f.player) shouldBe false
            verify(exactly=0) { f.rigs.mount(any(),any()) }

            f.runtime.state=f.runtime.state.copy(incident=f.runtime.state.incident!!.copy(
                working=working.copy(drive=working.drive!!.copy(rail=MineRailProgress()))))
            every { f.rigs.mount(f.runtime,f.player) } returns true
            f.controller.mount(f.runtime,f.player) shouldBe true
            verify(exactly=1) { f.rigs.mount(f.runtime,f.player) }
        } finally { paper.close() }
    }
    test("straight driving cuts every new face without a zero-speed tick during slow checkpoint writes") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val f = driveFixture(paper, startForward=5, startSide=4.5)
            f.tick()
            f.saves.first().complete(Unit)
            repeat(100) { tick ->
                f.tick()
                check(f.cart.velocity.z > 0) { "stopped tick=$tick at=${f.at} prepared=${f.runtime.state.incident!!.working!!.drive!!.prepared.size} saves=${f.saves.map { it.isDone }}" }
                f.at.add(f.cart.velocity)
                if (tick % 20 == 19) f.saves.filterNot { it.isDone }.forEach { it.complete(Unit) }
            }
            (f.at.z > 16) shouldBe true
            (f.runtime.state.incident!!.working!!.drive!!.carved.size > 30) shouldBe true
            f.runtime.state.incident!!.working!!.drive!!.carved.all {
                MineDriveLayout.driveable(MineDriveLayout.side(it),MineDriveLayout.forward(it))
            } shouldBe true
        } finally { paper.close() }
    }
    test("sideways steering and reverse excavation are allowed inside the owned volume") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val f = driveFixture(paper, startForward=20, prepared=true, heading=90f)
            every { f.input.isForward } returns false
            every { f.input.isBackward } returns true
            repeat(12) { f.tick(); (f.cart.velocity.x > 0) shouldBe true; f.at.add(f.cart.velocity) }
            every { f.input.isBackward } returns false
            every { f.input.isRight } returns true
            repeat(50) { f.tick() }
            (f.rig.heading > 180f) shouldBe true
        } finally { paper.close() }
    }
    test("bedrock and outer walls stop the complete machine without escaping or carving protected cells") {
        for (location in listOf(0.0 to 10, 14.0 to 20)) {
            val paper = MockBukkitTestRuntime.open()
            try {
                val (side,forward) = location
                val f = driveFixture(paper, startForward=forward, startSide=side, prepared=true,
                    heading=if(side>0) 270f else 0f)
                repeat(30) { f.tick(); f.at.add(f.cart.velocity) }
                f.cart.velocity shouldBe Vector()
                f.runtime.state.incident!!.working!!.drive!!.carved.all {
                    MineDriveLayout.driveable(MineDriveLayout.side(it),MineDriveLayout.forward(it))
                } shouldBe true
                f.scene.plan.blocks.filterValues { it=="minecraft:bedrock" }.keys.all { p ->
                    f.at.world.getBlockAt(p.x,p.y,p.z).type==Material.BEDROCK
                } shouldBe true
            } finally { paper.close() }
        }
    }
    test("cleanup fences an old write completion from a replacement operation") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val f=driveFixture(paper)
            f.tick()
            val old=f.saves.first()
            f.controller.cleanup(f.runtime.settings.id)
            f.runtime.state=f.runtime.state.copy(incident=f.runtime.state.incident!!.copy(
                objectiveNonce=2,working=f.runtime.state.incident!!.working!!.copy(drive=null)))
            f.tick()
            old.complete(Unit)
            f.controller.busy(f.runtime.settings.id) shouldBe true
            verify(exactly=0) { f.world.project(any(),any(),any()) }
        } finally { paper.close() }
    }
    test("reaching the goal reports completion and releases the native passenger") {
        val paper = MockBukkitTestRuntime.open()
        try {
            val f = driveFixture(paper, startForward=40)
            var reached = 0
            f.controller.tick(f.runtime,f.scene,1000,{true}) { _,_ -> reached++ }
            reached shouldBe 1
            verify(exactly=1) { f.rigs.release(f.player) }
            verify(exactly=0) { f.world.project(any(),any(),any()) }
        } finally { paper.close() }
    }
})

private class DriveFixture(val controller: MineDriveController, val runtime: MineRuntime,
    val scene: MineWorkingScene, val world: MineWorkingWorld, val rigs: MineDriveRig,
    val player: Player, val cart: Minecart, val saves: MutableList<CompletableFuture<Unit>>,
    val at: Location, val input: Input, val rig: MineDriveRig.Rig) {
    private var now = 1000L
    fun tick() { now+=50; controller.tick(runtime,scene,now,{true}) { _,_ -> error("goal not reached") } }

    fun replaceDrive(progress: MineDriveProgress) {
        val incident = requireNotNull(runtime.state.incident)
        val working = requireNotNull(incident.working)
        runtime.state = runtime.state.copy(incident = incident.copy(working = working.copy(drive = progress)))
    }
}

private class TraversalCountingCells(private val cells: Set<Int>) : AbstractSet<Int>() {
    var traversals = 0
        private set
    override val size get() = cells.size

    override fun iterator(): Iterator<Int> {
        traversals++
        return cells.iterator()
    }
}

private fun driveFixture(paper: MockBukkitTestRuntime, startForward: Int = 2,
    startSide: Double = 0.0, prepared: Boolean = false, heading: Float = 0f,
    type:MineIncidentType=MineIncidentType.TUNNEL_DRIVE,
    geometryVersion: Int = MineWorkingPlacement.CURRENT_GEOMETRY_VERSION): DriveFixture {
    val world = paper.server.addSimpleWorld("world")
    val plugin = paper.createSimplePlugin("DriveTest")
    for (x in -1..1) for (z in -1..3) world.getChunkAt(x,z).load()
    val p = MineWorkingPlacement(WorksitePosition(world.name,0,64,0),0,"test",geometryVersion=geometryVersion)
    val plan = MineDriveLayout.plan(p,type)
    plan.blocks.forEach { (pos,data) -> world.getBlockAt(pos.x,pos.y,pos.z).type = Material.valueOf(data.substringAfter(':').substringBefore('[').uppercase()) }
    val rail = type == MineIncidentType.RAIL_EXTENSION && geometryVersion >= 9
    val maxCells = if (rail && geometryVersion >= 10) MineDriveLayout.MAX_RAIL_CELLS else MineDriveLayout.MAX_CELLS
    val reserved = (0 until maxCells).filterTo(linkedSetOf()) {
        MineDriveLayout.driveable(
            MineDriveLayout.side(it,geometryVersion), MineDriveLayout.forward(it,geometryVersion), geometryVersion,
            rail=rail,
        )
    }
    val runtime = MineRuntime(mineV2Settings(), CuboidActivityRegion(world,"test",CuboidBounds(-20,50,-20,50,100,60)),5000,
        MineShiftState(engineVersion=2, phase=MinePhase.INCIDENT, sequence=1, resumePhase=MinePhase.MINING,
            incident=MineIncidentState(type,required=93,objectiveNonce=1,
                working=MineWorkingState(p,MineWorkingStage.EXCAVATE,
                    drive=if(prepared) MineDriveProgress(prepared=reserved) else null))))
    val at = p.position(0,1,startForward).location(world).add(startSide,0.0,0.0)
    val blocks = WorksitePreparedScene(world,runtime.settings.id,1,1,at,at,at,emptyList())
    val scene = MineWorkingScene(plan,blocks)
    val sceneWorld = mockk<MineWorkingWorld>(relaxed=true)
    every { sceneWorld.scene(runtime) } returns scene
    every { sceneWorld.project(runtime,any(),any()) } answers {
        runtime.state.incident!!.working!!.drive!!.carved.forEach { id ->
            for(up in 1..4) {
                val pos=MineDriveLayout.position(p,id,up)
                if(world.getBlockAt(pos.x,pos.y,pos.z).type!=Material.BEDROCK)
                    world.getBlockAt(pos.x,pos.y,pos.z).type=Material.AIR
            }
        }
    }
    val input = mockk<Input>(relaxed=true) { every { isForward } returns true }
    val player = mockk<Player>(relaxed=true) { every { currentInput } returns input; every { gameMode } returns GameMode.CREATIVE }
    var velocity = Vector()
    val cart = mockk<Minecart>(relaxed=true) {
        every { location } answers { at.clone() }
        every { this@mockk.world } returns world
        every { passengers } returns listOf(player)
        every { getVelocity() } answers { velocity.clone() }
        every { setVelocity(any()) } answers { velocity = firstArg<Vector>().clone() }
    }
    val rigs = mockk<MineDriveRig>(relaxed=true)
    val rig=MineDriveRig.Rig(cart,emptyList(),heading)
    every { rigs.ensure(runtime) } returns rig
    every { rigs.get(runtime.settings.id) } returns rig
    val port = immediateMinePort()
    val saves = mutableListOf<CompletableFuture<Unit>>()
    every { port.persistAsync() } answers { CompletableFuture<Unit>().also { saves+=it } }
    val controller = MineDriveController(plugin,sceneWorld,port,port,port,mockk(relaxed=true),rigs)
    return DriveFixture(controller,runtime,scene,sceneWorld,rigs,player,cart,saves,at,input,rig)
}
