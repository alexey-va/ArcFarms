# ArcFarms

Standalone RusCrafting Paper plugin that turns the existing shared farm,
lumbermill, and regenerating mine into three cooperative activities.
Activities use explicit cuboids or named WorldGuard regions. On Spawn, ArcFarms
protects the entire dedicated farm world `sp11` with `protect-world: true`.
Only the playable cuboid receives field indexing, normal objectives and HUD.
The default is false for shared worlds. Editors must enter farm edit mode.
Vanilla actions remain subject to other plugins and world-wide policies.

Every active objective is deliberately solo-completable. If nobody is present,
the objective pauses in place and resumes from the same shared progress when a
player returns. Only a completed objective enters the short configured cooldown
before the next one becomes available.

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
horse-drawn field machinery; `0` disables this variant. It receives a separate,
larger field bounded by `seeder-patch-size` and `seeder-patch-max-size`. The
driver mounts the glowing horse. The implement trails the horse and changes
from plow to seeder at the start of planting. Each section works beds within
`seeder-working-radius`. The former `seeder-pig-count`, `seeder-pig-spacing`
and `seeder-pig-lead-distance` keys now set the seat count, section spacing
and rear offset (minimum 1.85 blocks). The speed and catchup settings for
pigs are accepted for backward compatibility. Each mounted helper receives
the same contribution as the driver. The server finishes the last fraction
at the configured completion threshold without extra credit.
The rig is saved with the field before the first interaction. A legacy oversized
hand-worked field resumes with its existing plots and contributions. The care
tick replaces missing seats independently, repairs a lost horse and retries
on loaded outdoor beds when the original anchor is unavailable. The compass
points to the available horse or seat until the player mounts. Both field and
burrow compasses follow turns every tick without repeating target discovery.
When both bars are visible, the compass stays above the farm objective.
The resource pack supplies the same dial and icons as in dungeons. The text
strip remains available without the pack.
After either planting path, the boss bar switches to one
randomly selected field-care story before harvesting begins.
Every story is spread across the active bed instead of clustering around its
center:

- weeds place a configurable number of physical glowing roots; one root is one
  hoe action, so the displayed progress is the number of weeds removed;
- irrigation first dries the selected farmland, then exposes several valves
  that may be opened in any order. Each valve sends a bounded circular particle
  front across its assigned beds; the soil hydrates behind the front and the
  target counts only after the wave has actually completed;
- pollination asks the player to collect five configurable charges from a hive and carry them
  to distant flower patches, returning to the hive as needed;
- storm preparation distributes a configurable set of cover anchors across the
  actual field;
- scarecrow duty stocks one decoy stand at receiving. A solo worker places
  three scarecrows, while a group shares the configured `scarecrow-target-count`
  (five by default). The configured count and available beds cap both modes.
  The quota stays fixed once the stage starts. Walking to any free marker
  places the carried scarecrow automatically. Leaving the farm returns it;
- animal rescue spawns glowing tagged farm animals, attaches a visible leash
  when a player calls one, and leads them to the highlighted barn;
- crop disease begins with a few purple outbreaks. It grows locally around the
  live frontier only while someone is present, kills an untreated crop after a
  configured deadline, and stops at `disease-max-spots`. One outbreak is one
  hoe action; killed crops are journaled and restored in bounded slices only
  after the activity ends;
- a mole expedition temporarily replaces one bed with an entrance into a
  journaled underground maze. Its lair is deliberately separated from the
  entrance, side chambers break up the corridors, and weak one-hit moles roam
  underground until workers find the lair; the complete scene is restored in
  bounded slices afterwards.
- orchard care hangs a large randomized set of apples across every loaded,
  reindexed open tree canopy, while the player may collect any smaller
  configured quota. Apple display creation is spread across updates, and its
  model and interaction height can be tuned independently.

The current instruction and exact progress remain in the boss bar. The next
useful target has one restrained long-range particle column, while nearby
targets use glowing models and small local feedback. There is no failure timer:
an empty farm, one player, disconnect, chunk unload, or restart leaves the same
shared objective waiting. Finishing field care starts normal harvesting. Its
boss bar shows every unfinished crop with its current and required amount;
other active boss bars show only the current action and progress. The contract
name stays in the roomier farm scoreboard instead of consuming boss-bar space.
Only requested mature crops fill the order. The sidebar splits a large harvest into
even batches near 128 crops, with a small celebration on each completed batch.
All batches, the four cargo stages and the harvest meter above the centre
of the field derive from the shared order total. They award no extra items, credits, money or experience.

The implement draws its working width as it moves. Its wheels turn with travel,
and the driver sees the actual number of newly worked beds. Moving for three
seconds without reaching a fresh bed brings up directions to a missed plot.
A seated helper can point out another missed bed with either mouse button.
A mark alone never earns work credit.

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
Each contract owns its crop quota, possible care stories, possible incident,
customer, and cart cargo visual. It remains one shared indefinite objective and
does not add a second progress track.

Care fixtures do not assume that the map already contains hives, valves,
covers, scarecrows, or animals. By default ArcFarms finds a real hive where one
exists and otherwise creates temporary, tagged display fixtures and animals at
safe points derived from the selected field. `procedural-care-fixtures: false`
turns that behavior off for fixture-dependent stories; those stories are then
skipped until an administrator saves the required point. The optional points
are `hive`, `irrigation`, `covers`, `scarecrows`, and `barn`. Irrigation,
covers, and scarecrow points orient the procedural field layout without moving
one fixture off the crop beds. The barn falls back to the crop receiving point
until an administrator saves its own override. Any override can be removed with
`/arcfarms admin point <zone> <point> clear`.
Their entities are
removed when the story ends and are reconstructed from persisted state after a
restart.

Physical care density is controlled by `care-targets-per-player` and
`care-targets-max`; the portable defaults produce 15 objects for one worker and
cap the shared objective at 45. Disease timing and shape use
`disease-spread-seconds`, `disease-spread-radius`, and `disease-kill-seconds`.
Scarecrow delivery radius and carry height are configurable independently.
Scarecrows and harvest crates can be picked up either by right-clicking their
interaction or by walking onto them; their carried display stays in front of
the player. Processing cargo and lumber displays share the same carry geometry.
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

Three configured free-floating item displays stand on the path near the farm
entrance, each with a short text label and interaction hitbox but no barrel or
base block. At any time they issue a tagged unbreakable hoe, the
required seeds, or one infinite service water bucket. These tools cannot be
dropped, stored in another
inventory, used for unrelated farm changes, carried outside the farm, or moved
to another backend; ArcFarms removes them at every such boundary.

At each selected threshold one of the farm incidents starts. Every order picks
a deterministic count inside `incident-count.min..max`, so reloads cannot reroll
an active order, then distributes that count across
`incident-trigger-percents`. The spawn profile produces three to five distinct
interruptions per harvest, with at most one classic field disaster. New shifts
shuffle the selected special incidents with a stable seed. This preserves the
field disaster slot, difficulty, thresholds and final delivery. Saved shifts
without an order version keep their existing sequence. On entry an active
incident shows its current action. A giant crop is a physical sculpture.
Left- or right-click its outlined blocks with any item or an empty hand.
A personal compass leads to a remaining block, including the stalk. Stable
crop families and field positions rotate separately to vary the choice. Crop
fragments reflect the block hit and the last one triggers a final burst.
Barn fires show remaining work and a reusable spray. Frost recedes as warmth
returns. Face a charging boar and hold up the issued farm shield to stop it.
Only animal rescue uses the barn marker. A travelling funnel marks tornado danger.
A blocked irrigation canal places configurable debris along the route,
lets players clear it cooperatively in any order, and advances a visible water
trail only through the cleared prefix; night shift uses per-player night without changing the world clock,
spreads highlighted mature crops across the farm, and releases bounded,
non-persistent lantern patrols across the full indexed field. Fireflies and
short glints mark ripe targets. Patrol count scales
with the number of indexed usable beds between configured minimum and maximum
bounds, and patrols walk between in-region waypoints through Paper pathfinding
instead of being teleported. Each patrol carries an actual temporary `LIGHT`
block with chunk-PDC recovery. The market buyer offers a timed rush order
with a configured final money bonus. The shared clock starts on acceptance.
The compass then leads to ripe beds of that crop, including managed beds
outside the initial sample. Old menu clicks expire with their offer. Declining or timing out the market has no penalty
and never resets the main order. Market deadlines and every target or decision
are persisted; all non-timed goals still wait indefinitely when zero players
are present. Crop processing builds one temporary 9×5 workshop from a single
administrator anchor and its yaw. Workers carry raw crop packages from the
left rack into the central mechanism, cooperatively click while its moving
marker crosses a visible green timing sector, then carry finished packages to
the right pallet. The complete three-stage progress is durable, while the
bounded ItemDisplay, Interaction, and TextDisplay scene is non-persistent,
deduplicated on reconciliation, and recreated gradually after a reload. The
event has no failure timer and does not consume inventory items. Its one
long-range gold particle column, transparent labels, boss bar, scoreboard, and
stage titles all point at the same next action. Birds fly over the indexed field, eat crops and can be defeated
reliably with the service bow even inside a protected WorldGuard region. Food
delivery chooses one of the farm's named routes deterministically, persists
that choice across restarts and shows its riders a bounded personal particle
trail with a distinct next-checkpoint marker. A pest outbreak
places several breakable nests across distant parts of the field. Each nest can
spawn only a configured number of glowing silverfish, with a separate cap on
simultaneously living pests. The pests eat any configured crops around them to
open visible fighting space. Every eaten crop returns at its first growth stage
only after all nests and pests are gone. A
drought creates several widely separated patches of visibly dry dirt and
removes their dead plants. The total dry area is derived from the active garden
size, clamped by configured minimum and maximum bed counts, and distributed
between the configured number of patches. The service bucket may be poured on a
replaceable block within flow reach instead of only on the dry block itself. It
creates real flowing water: several pours may coexist, each flow spreads up to
normal vanilla reach, hydrates only the dry beds it actually reaches, and clears
plants without creating crop or seed drops. ArcFarms tracks and removes every
temporary flow after each pour. Managed plants remain absent
until the entire drought is resolved, then their captured state is restored at
the configured number of blocks per tick. Completed-order field recovery uses
the same batch limit, so a large mechanized field cannot produce one restoration
lag spike. Every incident pauses harvesting without resetting the main order.
Resolving it resumes the ordinary crop order at the next unfinished crop. The
first complete batch loads the parked cart. Subsequent batches fill it in
up to four stages. Handing in the last crate sends a short-lived display cart
down a clear lane while the crew is still beside it. Reconnecting, loading a
chunk or finishing the distant route cannot replay the departure. The tagged cart and its customer are reconstructed from
persisted shift state after reload or restart. Clicking the cart reports its
fill percentage; clicking the baker, mine supplier, or market trader repeats
the current order. Set `contract-scene.show-customer: false` in a farm zone to
hide the regular customer, badge and sign. The MARKET buyer stays available.
With `contract-scene.harvest-workers: true`, two local farmers walk to separate
ripe beds, gather a visual bundle and carry it back to the cart. They leave the
actual plants, inventory and counters untouched. The workers disappear when
the field empties or harvesting pauses. A blocked worker backs off after three
failed walks. The feature is enabled on Spawn and defaults to off elsewhere.
The customer waits beside receiving by default, while both
`cart` and `customer` support administrator point overrides. The final route
portal uses the exact `food-delivery-portal` point and falls back to receiving.
Both the convoy and raid entrances have glowing frames even with particles
off. Farm labels stay lit at night. Standing inside the convoy portal for
three seconds joins the active convoy: the first arrival
takes the driver seat, the second takes the gunner seat, and later arrivals join
as walking escorts. Ambush checkpoints are stable for one persisted delivery
but sampled from different route bands on later deliveries, so combat does not
repeat at the same coordinates every shift.
When the crop
quota is ready, every order enters the same two-step finale. A configured set
of interactive harvest crates first appears at the last crop. Players pick the
crates up by click or proximity and carry their visual displays to the
configured receiving point; leaving the farm
returns only the carried crate, while the shared delivery objective remains
available indefinitely. Delivering every crate then starts the named food route;
only finishing that route completes the order, restores the selected beds to
their captured pre-shift state, awards configured experience to online
contributors, and triggers participant and top-contributor recognition. Route
participants keep their temporary rifle, HUD, boss bar, damage eligibility and
night-time view while mounted or walking; those resources are released only
when they leave or the route itself ends.

Every modified bed is recorded before mutation in the owning chunk's Paper PDC
with its exact coordinates, original soil and crop block data, and current
recoverable crop state. Startup reconciliation uses those records after a hard
stop. `/arcfarms admin edit` remains authoritative during an active shift and
lets an administrator deliberately remove a bed and its ArcFarms record without
the current objective blocking the edit. For WorldEdit rebuilds, select the
area and run `/arcfarms admin unmanage <zone>` before or after replacing it; ArcFarms
removes every selected managed bed from its durable state and chunk ledger in
one operation. Phase-colored
particle columns mark the active patch from a distance; drought and delivery
use their own local action areas.

`MELON` and `PUMPKIN` are fixed block crops rather than preparation crops.
ArcFarms records their exact block data and coordinates in a separate chunk PDC
ledger before the first harvest, suppresses natural fruit placement from stems
inside the farm, and restores a harvested fruit at that same coordinate after
`fixed-crop-respawn-seconds`. Pending repairs are reconstructed whenever their
chunk loads. Before the fruit disappears, an atomic pending-repair journal is
also flushed to `data/fixed-farm-crops.json`; this closes the hard-stop window
before the chunk itself is saved. A solid obstruction is never overwritten;
both durable records are retained and retried instead.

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

`TORNADO` is a complication during `HARVESTING`: the crop order, progress,
contributions and harvest guidance continue normally. It consumes one scheduled
incident slot without creating a separate foreground objective. Workers receive
a six-second warning before the funnel pursues them for 45 active seconds. Sprint away from the funnel; its core deals one heart
of damage and lifts nearby players into a ten-block updraft before throwing them
outwards. Creative players participate and are lifted too; spectators do not
advance the event. Players on the farm see a rainy evening during the storm.
The 24-block funnel combines
six particle ropes, ground dust, a cloud crown and 28 tumbling block displays.
The funnel tears out up to twelve indexed beds every half-second within its
3.5-block ground footprint (half the configured radius, capped at four blocks).
Both soil and active crops are journalled before removal, restored after six
seconds or when the storm clears, and recovered through the existing chunk
ledger after an interruption. At most 144 beds are temporarily removed. Flying
soil and crop debris reuse the rival-raid grenade effect, cannot drop items or
place blocks, and expire after two seconds; their count is capped by the
configured debris count independently of the funnel displays. Visual updates run every
three ticks, with at most 40 displays and 283 particles per frame per nearby
viewer (including the warning ring). Particle recipients rotate through at most
eight viewers per frame to bound packet load on crowded farms. `special-incidents.tornado` controls the
warning, duration, movement speed, height, radius, debris count and hit damage.
The global particle and sound switches remain respected.

The storm clock pauses when no eligible workers remain. Finishing the crop order
ends the storm immediately and restores its temporary damage. Reload/restart keeps
completed seconds and reconstructs the scene with a fresh warning. Completion,
admin stage/reset, reload, shutdown and chunk reconciliation remove owned
visuals. Test with `/arcfarms admin event <zone> tornado`; it needs indexed,
loaded outdoor beds but no manually configured spawn point.

The `HELL_GREENHOUSE` incident builds a temporary greenhouse over an indexed
outdoor farm bed with pepper plants and a water cauldron. Right-click one ripe
pepper, then right-click the water cauldron with it; each cooled pepper counts
toward the quota and contribution. The default quota is four peppers. There is
no heat, expiry, evacuation or exit step: the incident completes automatically
when the quota is reached. Carried peppers do not expire; leaving returns the
plant for another worker. Legacy heat and evacuation settings remain readable
for configuration compatibility but no longer affect gameplay.

Placement searches across the loaded bed index (up to 4,096 anchors sampled
across the entire pool), instead of only the 32 beds nearest its centre. The
scene needs a loaded 9×11 footprint with five blocks of clearance. Shallow
irrigation water is allowed. Indexed crops can be cleared and beds one block
above or below the floor can be levelled temporarily. Soil and active crops are
journalled before modification and restored on cleanup, unmanage or chunk
reconciliation; later updates reprepare a restored active site. Buildings,
decoration, unsupported terrain and foreign recovery journals remain blockers.
The structure uses bounded nonpersistent displays and interaction hitboxes;
preparation never drops items or teleports players. Creative players participate,
and the clock pauses without eligible players inside the greenhouse.
A rejected admin start reports checked/indexed counts, specific reasons, example
coordinates and materials in admin chat and the server log. Paused scenes report
their reason once per change. Commands never report success for an incident that
immediately fell back to harvesting. Reload reconstructs the scene from saved progress; leaving
the farm or dying discards virtual cargo. Forced stages and shutdown remove the
scene. Settings live at `special-incidents.hell-greenhouse`; test with
`/arcfarms admin event <zone> hell-greenhouse`.

Barn fire seeds its configured initial hotspots at separate positions before
planning neighbouring spread. Wooden floors, beams, fences, slabs and stairs
are preferred over nearby road surfaces, including when a wooden surface is
above the nearest ground level. Existing hotspot, spacing and spread limits
still apply, and event fire cannot burn away the underlying building.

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
- `/arcfarms admin point <zone> <tool|seeds|water|crates|receiving|food-delivery-portal|cart|customer|travel|hive|irrigation|covers|scarecrows|barn|archery|fire-equipment|firewood|perk-vendor|processing>` —
  save the administrator's current world, coordinates, yaw, and pitch for a farm
  operation point. Non-travel points must be inside the farm and off crop beds.
  `firewood` is required explicitly before frost can start and never inherits
  `fire-equipment`; its woodpile, carried log, campfire markers and cold
  atmosphere update from configuration during reload. `food-delivery-portal`
  alone defaults to `receiving`.
  `processing` is the centre of the whole workshop: stand on a clear 9×5
  platform and face its front. ArcFarms validates the footprint and shows its
  outline plus the input, mechanism, and output columns immediately.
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
- `/arcfarms admin stage <zone> <preparation|planting|harvesting|seeder|weeds|irrigation|pollination|apples|covers|scarecrows|animals|disease|moles|pests|drought|birds|giant-crop|channels|night-shift|market|food-delivery|processing|barn-fire|frost|tornado|hell-greenhouse|delivery|complete|reset>` —
  switch the current farm to an exact QA stage while preserving normal recovery.
- `/arcfarms admin next <zone>` — advance to the next useful QA stage.
- `/arcfarms admin finish <zone>` — finish the current order through its normal
  completion and reward path.
- `/arcfarms admin event <zone> <seeder|weeds|irrigation|pollination|apples|covers|scarecrows|animals|disease|moles|pests|drought|birds|giant-crop|channels|night-shift|market|food-delivery|processing|barn-fire|frost|tornado|hell-greenhouse>` —
  start any exact farm story or harvest incident.

Farm counts, manual and mechanized patch sizes, machinery radius, spacing,
spawn/search radii, incident ranges/checkpoints, special-event quotas, display
scales, personal night time, crop/patrol spacing, patrol density, entity,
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
arrivals. A full inventory keeps the request eligible for retry; reminders are
limited to once every three seconds. Special shield, shovel, rescue rod and
vehicle weapon owners also retry. Objective cargo such as firewood, scarecrows
and processing packages retains its pickup-and-deliver gameplay.

Rival raid riders occupy separate seats that follow the ghast. A failed weapon
issue keeps the participant eligible for retry instead of ending participation.
`FarmRivalRaidFlightNavigator` owns session-local obstacle avoidance and stuck
recovery. It checks the ghast and rider deck against loaded world blocks through
`PaperFarmRaidFlightSpace`, tries short climb/side detours and, after two seconds
without progress on a blocked route, seeks a clear endpoint 16–32 blocks ahead.
Only recovery may skip a blocked segment such as a barrier wall. It immediately
moves the existing rider seats with the ghast and has a five-second cooldown;
ordinary movement does not teleport players or remove world blocks.
Raid defaults use 100 replenished husks with a separate 256-kill objective,
18 blocks of flight height and 36 grenade debris entities. Debris has a lower
upward impulse and still produces no item drops or entity damage. Worker
deaths yield no loot or XP; order rewards and their existing multipliers are
unchanged. Restoring an obstructed flight may increase completion throughput;
this release does not claim a measured income-per-hour change.
Tornado visuals and its survival clock pause when the field has no eligible
Survival/Adventure/Creative participants or an administrator is editing the farm.
Clearing the storm restores loaded damaged beds and returns player weather and
time to the world defaults; unloaded repairs remain in the chunk journal.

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
