# Real Paper mechanics tests

From the plugin root, use Java 25 and the sibling arc-core checkout at the
revision pinned in the E2E workflow. The shared action verifies Paper 26.3
build 277, ARC, ArcCore and PacketEvents. The Mineflayer clients use
Minecraft 26.3 protocol 777. These tests exercise server behavior and packets.
They do not render the Minecraft client.

Start the disposable ARC Redis from the workflow on port 6379. In a separate
terminal, run `REDISCLI_AUTH=e2e-secret sh src/test/e2e/fixtures/arc-chat-glyph-catalog.sh`
to keep the glyph catalog available to ARC's full runtime profile.

```bash
bash ../arc-core/.github/actions/paper-e2e/prepare.sh
TEST_TIMEOUT=90000 bash ../arc-core/.github/actions/paper-e2e/run.sh build/plugwright --shared-client plugwrightTest
```

The disposable server binds to 127.0.0.1:25565 under `build/plugwright`.
Run local Paper suites sequentially. The inventory fixture follows an ordinary
player from the Farm button to the saved travel point. The command scenario
checks public help, staff access and console-only diagnostics. A second player
reloads ArcFarms while the worker holds obsolete worksite equipment in storage
and the offhand. Denied reloads must be harmless. A successful reload must
clear only ArcFarms items, preserve personal stacks across reconnect and
finish without a failed sawmill save.

The farm scenario performs preparation with a hoe, planting, mandatory weed
care, harvesting, carrying a crate on foot, and mounted food delivery. It
checks persisted phase transitions, consumed crops, one completion, the bakery
contract's exact persisted experience entitlement, and no repeated reward after
rejoining. The rider's client must see a frozen midnight during the route and
a running daylight clock again on completion. The fixture uses the first common
contract, one crop and a short route. A world command accelerates growth.
Reward settings and difficulty scaling are unchanged.
Its receiving point uses the normal saved-point override, so procedural care
placement cannot move the delivery destination away from the test map.
Mineflayer lacks horse physics, so the mounted part sends normal client vehicle
movement packets while Paper validates the rider and route.

The legacy lumber scenario and its reward expectations are retired. Cedar
Sawmill uses focused domain, lifecycle, permission and packet-scene checks.
After activation, try the spawn portal as an ordinary player, finish a short
shift and the riverside dispatch, and verify a single workday stamp on the
completion that closes 2/3. Check that leaving removes the axe, hose and leash.
The offline scene preview does not exercise server permissions or Redis.

Mine and mine-lift E2E scenarios are removed while those mechanics are unfinished.
The disposable E2E configuration has no mine zones. Production mine code and
unit/integration coverage are unchanged.

ArcFarms networking is disabled. Other incident variants and cross-server state are not
covered by this suite. These disposable quotas do not change production rates:
vault and tokens remain unchanged; the tests assert XP and item rewards in
their own units without assigning a coin value to either.
Existing unit and Redis integration tests retain their coverage. GitHub Actions
runs E2E separately and uploads runner/Paper logs on every outcome.
