# ArcFarms

Standalone RusCrafting Paper plugin that turns the existing shared farm,
lumbermill, and regenerating mine into three cooperative activities.
Activities use explicit cuboids or named WorldGuard regions. On Spawn, ArcFarms
protects the entire dedicated farm world `sp11` with `protect-world: true`.
Only the playable cuboid receives field indexing, normal objectives and HUD.
The default is false for shared worlds. Editors must enter farm edit mode.
Vanilla actions remain subject to other plugins and world-wide policies.

One player can complete a shift alone. The shared farm order keeps its
progress when the field empties. Rush-delivery deadlines keep running, so a
returning player can continue the main order after the buyer has left. A
completed shift enters the configured cooldown before the next one starts.

## Public completion event

`ru.ruscrafting.farms.api.WorkShiftCompletedEvent` is emitted after a real
farm or mine shift completes. The sawmill stamps the shared workday separately.
It does not publish this reward event. The immutable API exposes
`eventId`, `kind`, `contributors`, and `zoneId`. The event ID is
`<server-id>:<kind>:<zone-id>:<sequence>` and is stable for the persisted
shift sequence, including after a plugin restart. Admin-forced completion
without player contribution does not emit this event.

## Job boosts

When ArcEcoJobs is available, each contributor's active `farmer` or `miner`
boost applies once when the shift reward is planned. Money scales after
difficulty, farm perks and the market bonus. The enterprise worker premium
stays fixed. XP scales after difficulty and remains vanilla player XP.
Items, commands, workday stamps and regular EcoJobs action rewards are separate.
The sawmill still has no monetary or XP payout.

For contributors who leave before completion, ArcFarms saves the last known
boost and checks each expiry at completion. Later purchases on another server
are visible only when the updated profile is loaded. A pending reward already
contains the final amounts, including after reconnects and restarts.
See the [balance assessment](docs/job-boosts-20261224.md).


## Enterprise participation

Farm companies retain the existing prices and money sinks. This build adds a
weekly choice of complete contract pools (small common, balanced, or rare),
share-weighted voting with a 20% turnout quorum, and advisory ballots for recent
workers. One confirmed ballot per player targets the next business week; ties
and missing quorum keep the previous plan. Defaults preserve the original pool.

Real completed farm orders advance permanent company milestones at 10, 25 and
50 orders, including ordinary shifts after the commercial quota is exhausted.
Workers can participate without buying shares. Personal contribution, pending
premiums, estimated dividends and the next settlement are visible in the company
menu. The customer scene displays project progress and a milestone badge.

A LIVE license unlocks its gross envelope cumulatively across its business
weeks, beginning with the first tranche immediately on activation. Unused
capacity carries forward; accepted obligations retain their original terms.
After expiry and all outstanding settlements, the remaining treasury is credited
once to owners' investment accounts. Credits survive offline time. There is no
forced offline sale, automatic renewal or secondary trading in this build.
Existing SHADOW profiles remain simulations and never pay money.

State owners: `domain/enterprise/WorksiteEnterpriseParticipation.kt`,
`WorksiteEnterpriseCapital.kt`, and `paper/enterprise/WorksiteEnterpriseService.kt`.
A failed ballot write suspends new ballots and policy application until a
validated reload reconciles the durable snapshot. Verify with `./gradlew test
shadowJar`; see the investment design for financial assumptions and limitations.

## Player flows

### Native menus

`/arcfarms` opens a native Minecraft dialog styled like ARC Help. Activities,
companies, reports, shares, investment confirmations, weekly plans, market orders
and farm perks use the same dialog navigation. The company button opens the farm
directly; reports and rules share a single Details screen. Worksite and plan
descriptions are visible without hovering; the share balance stays on the
purchase screen. Upgrade buttons show their full price and duration before a
separate Buy action spends points. Back buttons name their destination. Confirmation terms stay visible
in the body; informational cards open a detail screen. Back and Escape follow
the actual visited screens, while a fresh `/arcfarms` command starts a new flow;
the root keeps an explicit Close footer and links to `arc help`.

Native dialogs use the shared ARC Core runtime, including footer-only detail
screens and runtime-owned history. The arc-core release is pinned in
[build.gradle.kts](build.gradle.kts).

`ui.menu-presentation: DIALOG` is the default. `INVENTORY` explicitly selects the
previous presentation using the same content and actions. Native buttons are
bound to the current player, screen revision and runtime generation; replaced
screens and duplicate clicks cannot replay a purchase or navigation. Locale
text remains in both language files. `dialog-preview.yml` describes native
screens for the canonical RusCrafting renderer (text/layout preview; it does not
apply runtime palette transforms and approximates the exit footer). MockBukkit captures the narrow
native display boundary to verify actions and session lifetime.

### Harvest shift

Entering the farm starts a shared order by selecting a compact patch of existing
farm beds. The configured target is 100 plots on spawn; if the farm contains a
smaller connected patch, every available plot is used, while zero suitable
plots leaves the shift idle instead of creating an impossible objective. The
chosen coordinates are persisted before the plugin clears their crops and
returns the soil to dirt. Players till the marked quota with a hoe, then plant
the requested crop with its matching seed item. Seeds act as a tool and are not
consumed. Selected and previously discovered beds are kept at maximum farmland
moisture and protected from trampling and drying. Grass, mycelium, and podzol
spread into any block inside the farm region is always cancelled, even when
that block is not part of the current patch or durable recovery ledger.

Patch selection rotates between spatially distinct beds instead of always
starting beside the entering player. Beds are connected only on one height,
with a one-block irrigation channel allowed between rows. A selected bed grows
from the configured target to its full connected shape when that shape fits
under `preparation-patch-max-size`; larger fields remain hard-bounded. Recovery
may add the missing edge of an old partial bed without discarding existing
tilling or planting progress. Admin-forced field-care stages select a fresh
full-sized patch as well; startup automatically expands a legacy zero-progress
two-cell seeder patch, so this case does not require reindexing the farm.

The active patch, tilling progress, and planting progress survive an empty
farm, chunk unload, plugin reload, or process restart. Recovery replays an
unfinished patch release idempotently and reconciles already tilled or planted
blocks before accepting more actions. On every configured Nth shift,
`seeder-every-shifts` replaces both manual tilling and planting with
horse-drawn field machinery. Set it to `0` to disable this variant. It receives
a larger field bounded by `seeder-patch-size` and `seeder-patch-max-size`. On
Spawn, `seeder-start` places the glowing horse in the clearing near the entrance.
If that spot is unavailable, the rig checks its field anchor and then samples
loaded outdoor beds. The driver mounts the horse. The implement trails it and changes
from plow to seeder at the start of planting. Each section works beds within
`seeder-working-radius`. The former `seeder-pig-count`, `seeder-pig-spacing`
and `seeder-pig-lead-distance` keys now set the seat count, section spacing
and rear offset (minimum 1.85 blocks). The speed and catchup settings for
pigs are accepted for backward compatibility. Each mounted helper receives
the same contribution as the driver. The server finishes the last fraction
at the configured completion threshold without extra credit.
The rig is saved with the field before the first interaction. A legacy oversized
hand-worked field resumes with its existing plots and contributions. The care
tick replaces missing seats independently and repairs a lost horse. The compass
points to the available horse or seat until the player mounts. Both field and
burrow compasses follow turns every tick without repeating target discovery.
When both bars are visible, the compass stays above the farm objective.
The resource pack supplies the same dial and icons as in dungeons. The text
strip remains available without the pack.

The implement shows its working width as it moves. Its wheels turn with travel.
The driver sees a cyan trail on freshly worked ground and glowing markers on
missed strips, yellow for tilling and lime for planting. The compass points
ahead to the next pass or back to unfinished ground. The driver sees the count
of newly worked beds. After three seconds of travel without reaching a fresh
bed, the action bar also gives directions. A seated helper can point out a
missed bed with either mouse button. Marking a bed earns no work credit.

#### Field care

After planting, the team shares one randomly selected task. The plugin sets
the quota when the task starts, using the number of participants and available
sites. Joining or leaving later does not change it.

- **Weeds.** Use a hoe on the glowing roots. Each cleared root counts once.
- **Irrigation.** Open the valves in any order. A circular wave moves over
  the dry beds assigned to each valve. The soil hydrates behind the wave and
  the valve counts when its wave finishes.
- **Pollination.** Up to three 3×3 hives appear near the flowers. Right-click
  any hive to refill the pollen supply (five charges by default), then
  right-click marked flowers. Only the first pickup counts toward the shared
  goal. Each flower counts once.
- **Storm canopy.** Drive in the glowing stakes along the outer edge of the
  field. Each stake secures a rope and draws more of the blue canvas out
  from the central ridge. The finished canopy covers the whole patch. After
  reload the canopy opens to match the stakes already secured.
- **Scarecrows.** Pick up a scarecrow at receiving. A solo worker places
  three scarecrows, while a group shares the configured `scarecrow-target-count`
  (five by default). The configured count and available beds cap both modes.
  Walking to a free marker places the scarecrow automatically. Leaving the farm
  returns it.
- **Animal rescue.** Call a glowing animal on an outdoor bed and lead it by
  its leash to the barn. The solo quota is at most three animals. A group
  shares the configured `animal-rescue-targets` (six by default).
- **Ditch rescue.** Use the issued fishing rod to pull animals out of the ditch.
- **Crop disease.** Treat each purple outbreak with a hoe. The first spots
  appear near each other and spread locally while someone is present, up to
  `disease-max-spots`. Untreated crops die after the configured delay. ArcFarms
  records them and restores them in batches after the activity ends.
- **Mole burrows.** Use either mouse button on a marked entrance. Underground,
  the compass points to the next turn and shows the remaining path length to
  the den. Use either button on the den to clear it or on the exit to return
  to the surface. The plugin journals the tunnels and restores them in batches.
- **Orchard.** Collect glowing apples under the indexed tree canopies. The
  apples themselves mark where to pick, without arrows or particle columns.
  Spawn requests 25 apples from up to 200 placements. The bundled profile
  requests 10 from up to 40. Display creation runs in batches, with separate
  offsets for the models and their interaction boxes.

Field care waits for returning players. Once it ends, only requested mature
crops fill the order. The boss bar shows the current and required amounts
for every unfinished crop. The sidebar splits a large harvest into even
batches near 128 crops, with a small celebration on each completed batch.
All batches, the four cargo stages and the harvest meter above the arrival
square derive from the shared total. They award no extra items,
credits, money or experience.

#### Guidance and setup

The boss bar shows the current instruction and progress. Up to six colored
display arrows point down at groups of targets. The compass gives each player
the distance to their next target and can show up to eight markers in
different directions. Picking up cargo shifts guidance to the destination.
Between orders, the compass marks the arrival point, receiving and the perk
vendor.

While a player is inside an active farm, the optional `ui.farm-scoreboard`
sidebar expands that compact guidance into the contract name, current action,
contextual next-action hint, phase progress, every crop quota, and cart fill.
It restores the player's prior scoreboard on exit, reload, quit, or shutdown.
If another plugin replaces the
farm sidebar during a visit, ArcFarms yields until the player next enters the
farm instead of fighting it and causing flicker. The portable default does not
replace an existing sidebar; `replace-existing` is an explicit runtime choice.

Orders are complete contract variants rather than temporary multipliers. Most
shifts rotate through ordinary bakery, mine-supply, and market contracts; a
bounded configurable roll may choose one of the larger rare contracts instead.
Each contract sets its crop quota, eligible care tasks and incidents, customer
and cart cargo. The team shares one main order throughout the shift.

The `hive` point takes priority over an existing hive near the field.
With `procedural-care-fixtures` enabled, ArcFarms can also place temporary
hives on suitable ground. Turning it off leaves only the configured or
existing hive. The `irrigation`, `covers` and `scarecrows` points orient
the selection of real beds. Stakes stay on the perimeter. The `barn` point
defaults to receiving. Use `/arcfarms admin point <zone> <point> clear` to
remove an override. Temporary entities disappear when the task ends and
are reconstructed from saved progress after a restart.

With `care-targets-per-player: 15` and `care-targets-max: 45`, weeds use up
to 15 roots per worker and 45 in total. Irrigation and storm preparation each
use up to eight targets per worker. Pollination uses up to seven flowers per
worker plus the first shared hive visit. Valves, stakes and flowers each have
a team cap of 23. Disease timing and shape use
`disease-spread-seconds`, `disease-spread-radius`, and `disease-kill-seconds`.
Scarecrow delivery radius and carry height are configurable independently.
Scarecrows and harvest crates can be picked up either by right-clicking their
interaction or by walking onto them. During frost, the log rides diagonally
across the player's back. A client-side passenger follows each step while the
log turns with the body. Delivering it to a campfire removes only that display.
Bird incidents keep their defeat quota separate from the visible flock through
`special-incidents.birds.spawn-multiplier` (default `2`). Irrigation wave
height, spread, density, and ring pacing are runtime config, as are drought
growth speed and the smooth per-player night transition duration.

Dynamic animals and delivery crates prefer safe ground away from their
destination while staying within reach of a current participant. The general
search limits are `placement-min-objective-distance`,
`placement-max-player-distance`, and `placement-search-radius`. Animal rescue
adds its own `animal-rescue-targets`, `animal-rescue-min-spacing`,
`animal-rescue-max-player-distance`, and `animal-delivery-radius` controls.
Delivery crates use `delivery.spawn-radius` and
`delivery.min-crate-spacing`. Constrained fixtures degrade to
the best available safe position instead of making a story impossible.

ArcFarms issues the required hoe, seeds or reusable water bucket automatically.
Optional pickup points use floating items, short labels and interaction boxes.
They are hidden by default. Tagged supplies stay on the farm. Players cannot
drop them, put them in other inventories or use them to change unrelated blocks.

#### Harvest incidents

Each order chooses a count within `incident-count.min..max` and distributes
the incidents across `incident-trigger-percents`. The Spawn profile schedules
three to five incidents per harvest, including at most one classic field
disaster. A stable seed keeps the sequence across reloads. Saved shifts
without an order version keep their original sequence. Foreground incidents
pause the crop order and resume it at the next unfinished crop. The tornado
runs alongside harvesting. Food delivery is the final leg after the crates.

**Giant crop.** Left- or right-click the sculpture's outlined blocks with
any item or an empty hand.
A personal compass leads to a remaining block, including the stalk. Stable
crop families and field positions rotate separately to vary the choice. Crop
fragments reflect the block hit and the last one triggers a final burst.

**Boars and frost.** Face a charging boar and raise the issued shield.
The default group of three boars requires eight successful deflections.
The server samples planted beds for routes and checks the indexed soil near
each boar for trampling. During frost, carry logs from the woodpile to the
marked campfires. Burning fires raise the field temperature.

**Irrigation channels.** Use the issued shovel to dig the outlined dirt blocks
in any order. Each outline disappears as soon as its block is dug. Water flows
from the source through connected cells and catches up in batches when a gap
closes. The bundled and Spawn profiles use a 50-segment trench and a one-tick
completion delay. Automatic selection is disabled. Admins can start
`/arcfarms admin event <zone> channels`.

**Night shift.** The field turns dark for participants over two seconds,
leaving the world clock unchanged. Left-click, right-click or walk through
a firefly to collect it once without disturbing the crop. The default plan
places up to 90 fireflies. A solo player needs 12 and a group needs 24,
limited by available sites. The quota stays fixed once the night begins. Lantern
patrols walk between waypoints and avoid the receiving area. Their number
scales with the indexed beds, within the configured limits. Each patrol carries
a temporary `LIGHT` block with chunk-PDC recovery.

**Rush delivery.** Right-click the buyer by the cart. The order card shows
the crop, quantity, harvest time, pay bonus and time left to decide. One
player accepts or skips for the team. Acceptance starts a fresh harvest
window. Reopen the card to check progress. The compass leads to ripe beds
of the requested crop, including managed beds outside the initial sample.
The Spawn profile allows 107 seconds to decide and another 107 seconds
to collect 256 crops for a 25% shift pay bonus. Both deadlines survive a
restart and run even when the farm is empty. Skipping or missing either
deadline closes the offer and resumes the main order without the bonus.
Old menu clicks cannot answer a later offer.

**Crop processing.** Carry four raw packages from the racks to the millstone.
Step into the glowing ring to attach the lead automatically, then walk around
the millstone together for three turns. Collect the four finished packages
beside the machine and stack them on the empty wooden pallet. The
`processing` section sets `input-packages`, `machine-cycles` and `output-packages`.
The 9×5 workshop uses a central anchor and optional rack and pallet overrides.
Progress survives restarts. ArcFarms rebuilds the temporary displays and
interaction boxes in batches. The task has no failure timer and consumes no
inventory items.

**Birds and pests.** Use the service bow against birds over the indexed field,
including in protected WorldGuard regions. During a pest outbreak, look for a
group of glowing nests. Each hit with either mouse button shrinks the nest
until it breaks. The default is three hits per nest. ArcFarms issues a
temporary sword. One direct sword hit kills a silverfish. Each nest has a
spawn limit and the incident caps the number of live pests. Eaten crops return
at their first growth stage once the team clears every nest and pest.

**Drought.** Initial dry patches, like disease outbreaks and pest nests, use
a 25-block search radius around a shared center for that incident. New damage
favors the same area until suitable beds run out. The quota scales with garden
size between `drought-min-beds` and `drought-max-beds`. Pour the service
bucket on a dry bed or a replaceable block within flow reach. Several pours
can coexist. Each flow hydrates the beds it reaches and clears plants without
dropping crops or seeds. ArcFarms removes temporary water after each pour.
When the drought ends, it restores the captured plants in batches using
the same block budget as completed-order recovery.

**Barn fire.** Aim the issued water cannon and hold right-click to keep
the stream flowing. The water stays visible with particles off and stops
at the first obstacle. Only accepted shots can put out fires. The moving
foam and the tail of the stream grant no extra hits.

The Spawn profile limits fires to the inside of the barn with
`barn-fire.interior`. The plugin checks the actual vertical faces of the
timber walls and entrance frame, interior posts, hay bales and barrels
visible from the aisle. Floors, roofs and the road outside are excluded.
Each hotspot has one protected fire block and four glowing flame displays.
Extinguishing the group counts once. Up to six hotspots ignite initially,
then the incident can spread to neighboring sites while a flame remains,
up to 36 sites in total. Vanilla fire spread and block damage are disabled.
Recovery waits for the affected chunks before moving old hotspots and
preserves the team's progress.

**Tornado.** Keep harvesting and move away as the wind gets louder. The
directional wind, rain and evening light warn players of the approaching
funnel. The storm uses one scheduled slot. After six seconds of warning,
the funnel pursues players for 45 active seconds. The outer ring marks its
five-block pull radius. The inner ring marks the 2.8-block lift radius.
The core deals one heart of damage and lifts players up to ten blocks before
throwing them outward. Creative players also participate. Spectators do
not advance the storm.

The default 24-block funnel combines four spirals of dust, a cloud crown
and 28 displays for the funnel and airborne debris. Every three ticks the
particle pass rotates through at most eight nearby viewers. The settings
under `special-incidents.tornado` control warning time, duration, speed,
height, radius, debris count and damage. Global sound and particle switches
still apply.

Every half-second the funnel can lift up to twelve indexed beds within
half the configured radius (3.5 blocks by default, capped at four). At
most 144 beds can be missing at once. The chunk ledger records soil and
crops before removal. They return after six seconds or when the storm ends.
Flying soil and crop fragments expire after two seconds, drop nothing and
place no blocks. The terrain effect has its own debris budget.

The clock and visuals pause during admin editing or when no eligible workers
remain. Finishing the crop order ends the storm and restores the field,
weather and time. Unloaded repairs stay in the chunk journal. Reloading
preserves completed seconds and gives a fresh warning. To test, use
`/arcfarms admin event <zone> tornado` with indexed, loaded outdoor beds.

#### Cart and final delivery

The first completed harvest batch loads the parked cart. Later batches fill
it in up to four stages. Click the cart for its fill percentage or the baker,
mine supplier or market trader to repeat the order. The regular customer
waits near receiving by default. Admins can override `cart` and `customer`.
Spawn hides the regular customer, badge and sign with
`contract-scene.show-customer: false`. The rush-order buyer remains available.
The cart and customer are reconstructed from persisted shift state.

With `contract-scene.harvest-workers: true`, two farmers start in the field,
walk to separate ripe beds, cut and lift a visual bundle, then continue to
another bed. They work entirely in the field and leave crops, inventories
and counters untouched. They disappear when the field empties, a tornado
starts or harvesting pauses. A blocked worker backs off after three failed
walks. Spawn enables this feature. The bundled profile leaves it off.

When the crop quota is ready, pick up the harvest crates by click or proximity
and carry them to receiving. Leaving the farm returns the carried crate and
preserves the shared objective. The last crate sends the display cart down a
clear lane while the crew is still beside it. Reconnecting, loading a chunk
or finishing the distant route cannot replay the departure.

The last crate also starts a named food-delivery route. The portal uses the
exact `food-delivery-portal` point and falls back to receiving. A low blue
glass outline and arrow mark the entry square even when particles are off.
Stand inside for three seconds to join. The first arrival drives, the second
takes the gunner seat and later arrivals walk as escorts. The route and its
ambush checkpoints stay fixed across restarts. Later deliveries sample new
ambush points along the route. Riders see a personal trail and a distinct
next-checkpoint marker.

Each participant receives a temporary M1 Garand. Right-click to fire. Its
eight-round clip reloads automatically after the last shot. The resource
pack animates the shot and reload. The action bar shows the remaining rounds
and reload progress. Mounted and walking participants
keep their rifle, HUD, boss bar, damage eligibility and night view until they
leave or the route ends. Completing the route finishes the order, restores
the selected beds, awards configured experience to online contributors and
recognizes the crew and top contributors.

#### Field recovery

The pepper plantation is disabled. ArcFarms retains compatibility with
existing saves.

Every modified bed is recorded before mutation in the owning chunk's Paper PDC
with its exact coordinates, original soil and crop block data, and current
recoverable crop state. Startup reconciliation uses those records after a hard
stop. `/arcfarms admin edit` remains authoritative during an active shift and
lets an administrator deliberately remove a bed and its ArcFarms record without
the current objective blocking the edit. For WorldEdit rebuilds, select the
area and run `/arcfarms admin unmanage <zone>` before or after replacing it; ArcFarms
removes every selected managed bed from its durable state and chunk ledger in
one operation.

`MELON` and `PUMPKIN` are fixed block crops rather than preparation crops.
ArcFarms records their exact block data and coordinates in a separate chunk PDC
ledger before the first harvest, suppresses natural fruit placement from stems
inside the farm, and restores a harvested fruit at that same coordinate after
`fixed-crop-respawn-seconds`. Pending repairs are reconstructed whenever their
chunk loads. Before the fruit disappears, an atomic pending-repair journal is
also flushed to `data/fixed-farm-crops.json`. This closes the hard-stop window
before the chunk itself is saved. A solid obstruction retains both recovery
records for a later retry. With PacketEvents enabled, Creative players see the
fruit disappear immediately while the journal write completes. If the harvest
fails, the player sees the real block again. Credit still requires a successful
write and a final quota check.

### Cedar Sawmill

Enter the yard through the spawn portal or use `/arcfarms travel lumber`.
Fell the glowing tree with the work axe, cut three branches, right-click the
log to lead it to the mill, then start each of the two saw passes with the
lever. The overhead crane stores the boards. Some shifts also send the crew
across the bridge for dispatch. See [sawmill shifts](#sawmill-shifts).

### Mine expedition

Mine v2 advances a shared resource order through prospecting, mining, and
loading. Each order specifies the requested resources and their quotas;
participants contribute to the same progress. Incidents interrupt the work,
and resolving them resumes the same order. Runtime-owned ore uses the mine's
configured material mix and a durable block journal for restoration.

In mining-only zones, the shift completes once the shared ore quota and its
incident slots are finished. Contributors can collect a pending reward on
their next visit. If the quota is full and a scheduled expedition gate or
workshop station is missing, the scheduler tries other incidents allowed by
that order, one per retry. A replacement must start and be resolved to fill
the slot. Procedural events keep their slot while their scene is being prepared.

Mine incidents use the physical route. `TRACK_DAMAGE`, `TUNNEL_DRIVE` and
`RAIL_EXTENSION` share a temporary side-working entered on foot from a mine
floor: track damage clears the collapse, replaces missing rail sections and
escorts a checking minecart; tunnel drive seats the player in a tracked drilling
machine directly, without an entry marker (W/S to drill forward/backward, A/D to
steer, Shift to leave). Turn freely through 360 degrees inside the owned working;
the complete chassis stays within its boundary. Boring continues while driving,
with a durable preparation buffer ahead of the cutter. Bore to the glowing diamond cavern,
choose either side of the central bedrock islands, and automatically install
overhead lights. Both routes have room for the full machine to turn and reach
the cavern without reversing. New workings use geometry 8; saved older workings
keep their original terrain until their event ends. The helmeted return marker
in the cavern takes the player back to the lift, including after completion;
rail extension clears a collapse, lays one continuous line from clicked
markers and tests it with a cart. `ORE_WORKSHOP` is a separate fixed mapped
station chain in the upper-floor north alcove, with no side-working entrance.
Carry visible ore to the glowing front hopper and right-click it from the aisle.
One drive lever starts the crushing rolls. Crushed ore falls into the collector
and travels along the connected belt into the furnace automatically. Use the
furnace air lever to keep its visible thermometer in the green band; once the
melt is ready, the tap remains ready until clicked. Watch the metal pour, cast
and cool, then collect the finished billet from the end of the connected line.
There are three batches, with no intermediate carry between connected machines.
Controls have their own hitboxes, animation and next-action glow. Machines stay
visible between events and leave the main aisle clear. Temporary cargo never
becomes ordinary loot.

Three off-site expeditions open through the glowing `expedition_gate` point.
One location of each kind is prepared ahead of time and retained across restarts.
Use `/arcfarms admin expeditions status` to inspect the stock, or
`/arcfarms admin expeditions rebuild [all|last_descent|drilling_ark|dead_factory]`
to replace unused locations. Permanent sites return to the ready stock after use;
ordinary completion does not regenerate their terrain or erase administrator edits.
`/arcfarms admin expeditions edit [kind|off]` opens the explicit machine-placement
editor on an idle site. Select a whole assembly with right-click, use F for the
move/rotate panel, then save or cancel. Positions persist across restarts.

Creature nests stay inside the walkable ring. Their glowing creatures pursue players
on the same floor, including creative players, and temporarily chew through nearby
rock and ore. Their bounded damage is journaled and produces no drops. Ordinary
ore orders mark the four nearest exposed, still-needed ores with bright particles.
**The Last Descent** crosses a 48-block abyss on an open-front lift. Repair its
jammed brake on a suspended balcony, restore power with one cell, restart the
deep pump and ride back to the upper pier. **Drilling
Ark** sends a tracked machine through branching caves: load fuel, clear its
jammed drill, refill coolant and bring crystal cores aboard before returning.
**The Dead Factory** keeps one west-to-east production line and its ore bunker:
start the line at the crusher console, push an ore-and-coal cart to its inlet,
and engage the crushing rolls. The connected belt carries the processed mix
straight into the furnace. Heat it for six seconds, release at the green signal,
then dose molten metal into the casting bed. Close the pour at 100–130%; an early
stop or overflow allows a retry. The crane transfers the casting to the roller
conveyor, which feeds the press. The finished gear remains visible for twelve
seconds before return. The entrance portal remains usable throughout.
External diesel equipment, pumps, waterwheel and their preparation controls are
removed from current scenes. A three-second console start grants only the
remaining historical setup credits, so unfinished saves continue without a
removed target. The central crusher keeps turning until the event ends.
This cleanup removes owned displays and preserves the permanent map and saved
poses of surviving machines. Temporary carts disappear on delivery, departure,
disconnect, stage change or reload. No inventory items or extra drops are created;
the ten factory checkpoint credits and completion reward path are unchanged.
Interactable targets glow; carried loads and moving machine parts are visible.

The scenes use deterministic noise geology and authored industrial landmarks.
Their routes, machine sweeps and station clearances are reserved before detail
placement. Permanent expeditions return participants on completion and retain
return portals at rest. Their terrain remains until an explicit idle-site rebuild.
Temporary lateral workings retain their departure grace and cleanup deadline.
Temporary cargo and scenery produce no ordinary loot. See
[`docs/mine-expeditions.md`](docs/mine-expeditions.md) for setup and verification.

The source controller, scheduler, component graph, and domain lifecycle are
wired in the current tree. The release evidence is recorded in
[`docs/mine-scenarios.md`](docs/mine-scenarios.md). World placement, recovery of
an active event on the server, and real-client interaction still need gameplay
QA; activation alone does not prove those journeys.

Farm incidents, mine instability, phase changes, and completions use localized
titles, boss bars, sounds, and particles. Completion fireworks are client-side
particles and sounds only: no firework entity, explosion, damage, or block
change is created.

Each farm may configure one streamed background track. ArcFarms plays it from
the player's own Adventure sound emitter while they remain inside the farm,
stops it on every exit/reload/shutdown boundary, and restarts it only after the
configured duration. A per-player session guard prevents movement and the
periodic region check from starting the same track twice.

## Network workday

ArcFarms uses its own `arc-core-redis` connection and protocol; it does not
load configuration, state, or APIs from ARC. Significant transitions can be
relayed between Paper servers through Redis, but player-facing network
announcements are disabled by default. When enabled, calls include a clickable
route to the configured worksite.

Every completed public farm, mine or sawmill shift stamps the persistent network
workday. All three different stamps complete one cycle, trigger a cosmetic
network celebration when announcements are enabled, and immediately open the
next cycle. Atomic Redis compare-and-set prevents duplicate cross-server stamps.

## Sawmill shifts

The Cedar Sawmill worksite runs only on `server-id=spawn` in
`rc_atelier_cedar_sawmill`. Every admission and gameplay input requires
`arcfarms.lumber` (default true). An explicit denial also applies to admins.
Spectators, players in edit mode and players without access receive no tools,
block overlays, scene or HUD.

The shared round follows an existing tree through chopping, falling, three
branch cuts, log hauling, two circular-saw passes and automatic crane delivery
to the indoor warehouse. The saw uses the existing five models at scale 1.7;
the old public, infinitely replenishing demonstration is retired. Each lever
press advances one pass and returns to OFF after that pass.

On shifts 3, 7, 11 and so on, the crew also prepares a shipment for the
outdoor crane. Follow the markers across the bridge, right-click the glowing
spruce or oak stack inside the riverside warehouse, then right-click the red
call button on the crane post outside. The private button and stack tag vanish
when the call is accepted. The fixed outdoor crane stays part of the map.
The two steps survive a restart and any crew member can continue. If loaded
blocks no longer support the route, the indoor delivery ends the shift.
Unloaded chunks never count as a missing fixture.

Two local incidents alternate on every second log; the first round is ordinary.
`FEED_JAM` stops between saw passes and is cleared by walking two complete laps
with the outdoor crank. `SAWDUST_SMOLDER` stops before the crane transfer and is
cleared by aiming the temporary hose at three distinct sawdust piles. The same
tree, completed passes and cargo resume afterwards. Completed crank laps and
extinguished piles are durable; a partial lap is released with its operator.
Both scenes use private displays and particles, with no fire or terrain writes.

The existing `/arcfarms admin worksite lumber cedar_sawmill` route exposes
`status` and `incident <feed_jam|sawdust_smolder>`. Forced incidents require a
stopped saw or uncollected boards; they replace the current incident without
moving the workpiece. Motion and transport are never interrupted by this route.

Trees and cargo are private packet displays. The selected tree is replaced by
a private glowing clone during chopping, with a notch, recoil and wood chips
on accepted hits. A 2×2 trunk is one target from every side. Either mouse
button with the work axe counts toward the same five hits. A recovered chop
uses the current trunk and crown without discarding the crew's progress.
Falling leaves a two-block-high stump. These are per-viewer block
overlays; no terrain blocks are written. The roof-mounted crane works below the
existing ceiling and moves the sawn stack from the west receiving table into
the warehouse. Players do not carry the boards.
Cleanup restores the current world block data, including edits made by other
players. State is stored under the nullable `lumbermills` field of schema 1;
old state files remain readable. Rejoining, dying or losing access releases
owned tools and cargo. Restart recovery releases carriers and stops the saw;
an interrupted crane transfer resumes from the receiving table.

Once a completed round with player contributions is saved, the controller
submits one `LUMBER` stamp to the shared workday. Loading an already finished
round submits nothing. As with other worksites, Redis delivery is asynchronous.
The historical baseline is `docs/lumber-beta-economy-20261026.json`. Opening
admission changes the workday from two attainable stamps to three. For one
player or a group, 1, 8 and 60 shifts each still yield zero coins, zero tokens,
zero XP, zero inventory goods and zero enterprise income. There is no global
contribution payout or stock to sell, trade or submit to contracts.

## Commands

Local console operators can inspect and rebuild mine
indexes with `/arcfarms admin worksite mine <zone> status` and
`reindex start|tick|cancel`. Starting a shift or forcing an incident still
requires a player. Relocate only idle mines with an empty block-recovery
journal, retain their zone IDs, and finish reindexing after changing world or
bounds before opening the new worksite to players.

Every `/arcfarms admin` subcommand accepts a trailing `help`. Contextual lists
are available through commands such as `/arcfarms admin point <zone> help`,
`/arcfarms admin stage <zone> help`, and `/arcfarms admin event <zone> help`.

- `/arcfarms` — localized activity menu and current state.
- `/arcfarms status` — compact status for all configured zones.
- `/arcfarms top <farm|lumber|mine>` — contribution leaderboard.
- `/arcfarms travel <farm|lumber|mine>` — route to the exact configured server,
  world, and location.
- `/arcfarms reload` — validate and reload configuration/locales (admin).
- `/arcfarms admin` — local shift availability, farm and mine counts, and
  pending storage requests. The local console and online players with
  `arcfarms.admin` can open it. Use `/arcfarms admin help` for the full list.
- `/arcfarms admin edit` — toggle deliberate farm-bed deletion and PDC cleanup;
  edit mode stays authoritative even during an active scene (admin).
- `/arcfarms admin inspect` — toggle read-only block inspection. Clicking a
  block prints its BlockData, fixed-crop or bed ledger entry, pending restore,
  and current patch/incident ownership.
- `/arcfarms admin point <zone> <tool|seeds|water|crates|receiving|food-delivery-portal|cart|customer|travel|hive|irrigation|covers|scarecrows|barn|archery|perk-vendor|processing|processing-input|processing-input-2|processing-input-3|processing-input-4|processing-output|fire-equipment|firewood|ditch|rival-farm>` —
  save the administrator's current world, coordinates, yaw, and pitch for a farm
  operation point. Points other than `travel` and `rival-farm` must be inside
  the farm and off crop beds. Set `rival-farm` in the same world within the
  configured raid distance from receiving. The `ditch` point overrides the
  automatic rescue site. Frost requires a separate `firewood` point. Its
  woodpile, carried log, campfire markers and cold atmosphere update on reload.
  The `food-delivery-portal` point defaults to `receiving`.
  To set `processing`, stand in the center of a clear 9×5 platform and face
  the front of the workshop. ArcFarms validates the footprint and previews the
  layout. Use the four `processing-input` points to position individual racks
  and `processing-output` to place the pallet.
- `/arcfarms admin point <minezone> <ore_input|ore_crusher|ore_furnace|ore_output|ore_shipping|working_1..working_12|expedition_gate>` —
  save the player-feet location and round the facing yaw to a cardinal
  direction for a mine entrance or fixed workshop station. These locations can
  be adjusted by administrators inside the mine region.
- `/arcfarms admin point <minezone> <kind> clear` — remove a mine-point
  override and let a bundled map point apply again when one is available.
- `/arcfarms admin points <minezone>` and `/arcfarms admin point <minezone> help` —
  list effective mine points or show all accepted entrance and station kinds.
- `/arcfarms admin point <zone> <point> clear` — remove an administrator point
  override and return to the configured or procedural placement.
- `/arcfarms admin points <zone>` — list the effective configured and overridden
  farm points.
- `/arcfarms admin unmanage <zone>` — remove ArcFarms control and recovery
  records from every managed bed or fixed crop inside the player's exact
  WorldEdit selection.
- `/arcfarms admin blockreset <zone>` — while the farm is idle, rebuild its
  durable block index from the playable region. The bounded two-phase
  scan records usable farmland, fixed melons/pumpkins, and open leaf anchors;
  it keeps indexed farmland wet and excludes beds covered by structures,
  stems, or fixed fruit. Use the optional `status` argument to inspect progress.
- `/arcfarms admin backup <zone> save` — save the current cuboid WorldEdit
  selection as an immutable Sponge v3 schematic plus a validated SHA-256
  manifest under server-owned plugin data. `list` and `status` inspect it.
- `/arcfarms admin backup <zone> restore <id>` — restore the schematic to its
  original coordinates in bounded tick slices. ArcFarms first saves the exact
  target bounds as a `pre_restore` safety backup, then rebuilds the farm block
  index; a failed restore leaves the farm paused.
- `/arcfarms admin route <zone> start [name]` — record a named food-delivery
  route on foot. Omit the name for the backward-compatible `main` route; use
  `finish`, `status [name]`, `clear [name]`, or `cancel` to manage recordings.
- `/arcfarms admin stage <zone> <preparation|planting|harvesting|seeder|weeds|irrigation|pollination|covers|scarecrows|animals|ditch-animals|disease|moles|apples|pests|drought|birds|giant-crop|channels|night-shift|market|food-delivery|processing|barn-fire|frost|boar-breakout|rival-raid|tornado|delivery|complete|reset>` —
  switch the current farm to an exact QA stage while preserving normal recovery.
- `/arcfarms admin next <zone>` — advance to the next useful QA stage.
- `/arcfarms admin finish <zone>` — finish the current order through its normal
  completion and reward path.
- `/arcfarms admin event <zone> <seeder|weeds|irrigation|pollination|covers|scarecrows|animals|ditch-animals|disease|moles|apples|pests|drought|birds|giant-crop|channels|night-shift|market|food-delivery|processing|barn-fire|frost|boar-breakout|rival-raid|tornado>` —
  start any exact farm story or harvest incident.

Farm counts, manual and mechanized patch sizes, machinery radius, spacing,
spawn/search radii, incident ranges/checkpoints, special-event quotas, display
scales, personal night time, firefly and patrol spacing, patrol density, entity,
movement and route refresh, market timer and bonus, apple completion/placement
counts, spawn batching and display/hitbox height,
block-reindex and backup batch/size limits, display
scale/offset/view range, care timings, drought/pest tuning, UI toggles, sounds,
particles, rewards, fixed-crop respawn delay, restoration batch size, and
operation points are hot-reloadable. Farm and mine reconcile their active
runtime aggregates in place. Cedar rebuilds its scene from the saved round,
releases hauling and crank operators, and stops a running saw. Players can
restart the unfinished pass at the lever.

Supplier-backed presentation, locale, navigation and enterprise policy changes
apply in the same accepted generation; already open ArcFarms menus are redrawn.
`state.shift-start-persistence` also reloads live: it controls the initial and
maximum retry delay plus log cadence for an unconfirmed atomic start write. Such
a write keeps the accepted shift and enterprise reservation locked and retries
the current snapshot until durable success; it is never treated as a safe
rollback.

A full restart remains required only for construction-time topology:
`enabled`, `server-id`, `network.enabled`, Redis connection/identity settings,
zone ids and region/bounds references, the lumbermill world and its forest and
worksite bounds, worksite `engine-version`, the plugin JAR itself, and server-wide living-entity tracking
in `spigot.yml`. The reload command rejects those changes before touching the
active runtime and reports the restart requirement. New Cedar rounds select
their tree inside both the forest and the worksite. A saved tree in the
configured world and forest can resume across restarts, including older trees
whose roots lie outside the worksite. An enterprise `company-id`
additionally requires an explicit accounting migration; ordinary
`/arcfarms reload` rejects it. A rare unconfirmed enterprise state-write failure
stops the plugin, so gameplay never continues on an ambiguous accounting
generation.

The following QA tools require an online player with `arcfarms.admin`.

- `/arcfarms admin qa <zone> status` — print the exact shift, patch, crop damage,
  order rarity, customer, cart fill, water-flow, care targets, animal followers,
  nest, pest, and delivery state used by the server.
- `/arcfarms admin qa <zone> contract <order-id>` — reset the QA scene and start
  that exact ordinary or rare contract with normal patch selection.
- `/arcfarms admin qa <zone> stage <stage>` / `event <story>` / `next` / `finish` —
  force a deterministic QA transition without waiting for random gameplay.
- `/arcfarms admin qa <zone> give <tool|seeds|water|archery>` — issue the tagged service
  item for the requested interaction, even before that stage is active.
- `/arcfarms admin qa <zone> show` — repeat active-target and configured-point
  columns for five seconds. `point` lists exact coordinates and `reset`
  removes temporary entities/water and restores managed blocks.

## PlaceholderAPI

When PlaceholderAPI is installed, ArcFarms exposes the persistent all-time farm
contribution table for CMI holograms or Citizens scenes:

- `%arcfarms_farm_top_1_name%` through rank `50`;
- `%arcfarms_farm_top_1_skin%` — the same resolvable account name for a skin
  provider, falling back to the UUID;
- `%arcfarms_farm_top_1_uuid%` and `%arcfarms_farm_top_1_score%`;
- `%arcfarms_farm_score%` and `%arcfarms_farm_rank%` for the viewing player.
- `%arcfarms_farm_weekly_top_1_name%`, `%arcfarms_farm_weekly_top_1_skin%`,
  `%arcfarms_farm_weekly_top_1_uuid%`, and `%arcfarms_farm_weekly_top_1_score%`
  through rank `50` for the current Moscow-time week;
- `%arcfarms_farm_weekly_score%` and `%arcfarms_farm_weekly_rank%` for the
  viewing player. The weekly table rolls over at 00:00 Monday without changing
  the persistent all-time table.

Replace `1` with the desired rank. Missing ranks return an empty string.

The menu uses the same exact destinations as `/arcfarms travel`. Local routes
use Paper asynchronous teleportation. Remote routes store a short-lived Redis
ticket, switch the player through the proxy, and consume that ticket on the
destination backend before the world teleport. Empty menu slots may use a
server-owned `ui.menu-background` Material/CMD style; the bundled default leaves
that override disabled. Reload remains available as a command, not as a GUI
button.

## Runtime ownership

- Tracked configuration, Redis profile, and active locales:
  `plugins/ArcFarms/{config.yml,modules/redis.yml,lang/{ru,en}.yml}` on
  `classic`, `classic_survival`, and `parkour`.
- `classic` owns all gameplay zones. The survival and parkour installs have no
  zones and act only as network relays.
- The same locale files are bundled as first-install defaults in the JAR.
- Server-owned state: `plugins/ArcFarms/data/`.
- WorldGuard is required only on a gameplay node that names WorldGuard regions.
  Empty relay nodes and explicit-cuboid lab profiles load without it.

## Reliability boundaries

`ArcFarmsService` now orchestrates several focused lifecycle owners instead of
keeping every mutable concern in one collection. Reload uses separate task
scopes: journal/database callbacks receive a fresh epoch and stale completions
are rejected; in-progress gameplay delays survive because runtime identities are
preserved; periodic loops restart so new intervals apply immediately. Pollination charges
are scoped to an exact farm and shift. `FarmRewardLedger` owns deduplication and
the persist-before-delivery claim transaction with exact rollback on storage
failure. Giant-crop recovery has a bounded, strictly validated chunk-PDC codec;
a journal entry remains durable until its original block data was actually
decoded and restored.

Architecture tests forbid scheduler bypasses in the service. New stateful gameplay subsystems must be
introduced as focused owners with their own invariant tests rather than adding
more service-local maps.

The reusable worksite layer is split by ownership:

- `WorksiteModule` is the lifecycle contract for one activity type;
- `WorksiteModuleRegistry` aggregates availability, access, status, ticks, and
  optional block/interact/movement event capabilities;
- `PaperWorksiteAdapter` implements the narrow access, audience, state, task,
  statistics, and network ports; `WorksitePorts` groups them only at composition roots;
- `LumbermillVersionedModule` composes the shared `LumberController`,
  durable `LumberEngine`, bounded tree index and private packet presentation;
- `MineController` owns every mine zone, reservations, journal reconciliation,
  extraction, and block recovery;
- `FarmRuntimeFactory` and `ArcFarmsRuntimeValidator` centralize multi-zone farm
  construction and fail-closed reload/world validation.

Worksite terrain scans use `PaperChunkSnapshotCapture` on the shared native
budget and pass the resulting loaded-chunk snapshots to worker-side planning.
[Worksite scanner](src/main/kotlin/ru/ruscrafting/farms/paper/worksite/WorksiteAsyncBlockScanner.kt)

Add another activity by implementing a controller behind `WorksiteModule`; do
not add its runtime list or state machine branches back to `ArcFarmsService`.
Paper-only behavior that MockBukkit cannot emulate stays behind an injectable
adapter. CI runs controller tests with the shared Paper 26.3 and MockBukkit
test kit. The private configuration job supplies farm and mine profiles.
Plugwright runs a native 26.3 client through the farm menu, a mounted delivery
and a reconnect to check that the reward is recorded once.

## Build

```bash
./gradlew shadowJar
```

This is the fast developer-workstation lane. For a focused change, run the
relevant unit test explicitly, for example
`./gradlew test --tests '*WorksiteLifecycleContractTest' shadowJar`. Full `clean check shadowJar`
verification, Testcontainers, and platform acceptance are opt-in; the leased
`./scripts/mc lab` workflow is described in `AGENTS.md`.

The deployable artifact is `build/libs/ArcFarms-<version>.jar` from `shadowJar`.

## Isolated gameplay QA

`scripts/lab/plugin-configs/ArcFarms/config.yml` defines three small cuboid
fixtures. The player-bot session exposes only the fixed `arcfarms` operations
`fixture-setup`, `reload`, `travel`, `debug-controls`, `scoreboard`, `market-flow`, `night-shift`, `channels-flow`, `giant-crop`, `orchard-flow`, `care-stories`, `seeder-rig`, `drought-flow`,
`pest-stability`, `farm`, `lumber`, `mine`, `status`, and `fixture-cleanup` on
the lab port and documented OP QA identities; it accepts no command or target
arguments. Always clean the scene after a smoke run.
The legacy `lumber` fixture operation targets retired mechanics and is not an
acceptance scenario for Cedar Sawmill shifts. See `src/test/e2e/README.md`.

### Farm upgrades and automatic equipment

The perk vendor offers eight independent 72-hour upgrades. Defaults are a 5×5
harvest area, +60% movement speed, a hearty ration (2 hearts and full food every
3 seconds), +75% order money, Strength II, Resistance II, Fire Resistance and
Jump Boost II. Prices and effects remain under each farm zone's `perks` settings.
The menu shows effective configured values and preserves existing purchases.

Equipment pickup displays are optional and hidden by default
(`farm-zones.<id>.supply-points-visible: false`). Required tools, seeds, water,
archery and fire equipment are checked every farm tick, including for late
arrivals. If an inventory is full, ArcFarms retries and limits reminders
to once every three seconds. It also retries shields, shovels, rescue rods,
pest swords and vehicle weapons. Players still pick up and deliver firewood,
scarecrows and processing packages themselves.

Rival raid riders enter through the purple portal and occupy separate seats
on the ghast. The first two hotbar slots hold the mounted machine gun and
the M79 grenade launcher. Select either weapon and left- or right-click
to fire. The raid issues both weapons together. If the inventory lacks room
for displaced items, the player stays in the party and the plugin retries.
`FarmRivalRaidFlightNavigator` owns session-local obstacle avoidance and stuck
recovery. It checks the ghast and rider deck against loaded world blocks through
`PaperFarmRaidFlightSpace`, tries short climb/side detours and, after two seconds
without progress on a blocked route, seeks a clear endpoint 16–32 blocks ahead.
Only recovery may skip a blocked segment such as a barrier wall. It immediately
moves the existing rider seats with the ghast and has a five-second cooldown;
ordinary movement does not teleport players or remove world blocks.
The raid replenishes a group of 50 husks toward a 256-kill objective. Flight
height is 24 blocks in the bundled profile and 29 on Spawn. Grenades use
up to 24 pieces of debris. Debris deals no damage and drops no items. Worker deaths
yield no loot or XP. The order keeps its configured rewards and multipliers.

Mine extraction paths may set `mine-zones.<id>.extraction.rail-materials` to a list of solid floor materials. An empty list preserves automatic floor discovery; a nonempty list restricts wagon route anchors while keeping rescue and nest anchors unchanged. Reindex idle zones after changing the route materials or relocating a worksite.

The optional animated mine lift is owned by `paper/mine/lift/MineLiftRuntime`.
Configure `modules/mine-lift.yml` and restart after surveying and clearing the
exact cabin path. The source default is disabled. Panels and `/minelift` provide
local calls and floor selection; `/minelift status` is the administrative readback.
One cabin carries four passengers and queues other floor calls. Passenger return
locations are committed before mounting and acknowledged only after a safe saved
arrival. No inventory, game mode, rewards or world blocks are changed by the lift.
Run `./scripts/test-mine-lift` for motion and crash-journal checks; native passenger
movement and display animation additionally need a Paper client smoke.

### Inspect the farm without changing the shift

Only the local server console can run `/arcfarms debug`
or `/arcfarms debug communal_farm status`. The current snapshot includes
service readiness, storage backlog and timings, workday, pending mine blocks,
sawmill phase, field protection, progress,
horse and seat availability, placement rejections and the last recovery.
Ages are milliseconds since the observed event in the current scene.
No repair, entity scan, chunk load or database request is triggered.
Existing commands that change a shift still require an administrator in game.
