import assert from 'node:assert/strict';
import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import { test, expect, waitUntil } from '@drownek/plugwright';

test('ordinary players can read help, only staff can administer and debug stays console-only', async ({ player }) => {
  player.chat('/arcfarms help');
  await expect(player).toHaveReceivedMessage('/arcfarms status');
  const denied = player.getMessageBufferIndex();
  player.chat('/arcfarms admin');
  await expect(player).toHaveReceivedMessage('You do not have permission.', { since: denied });
  await player.makeOp();
  const granted = player.getMessageBufferIndex();
  player.chat('/arcfarms admin');
  await expect(player).toHaveReceivedMessage('Work shifts available', { since: granted });
  const debug = player.getMessageBufferIndex();
  player.chat('/arcfarms debug');
  await expect(player).toHaveReceivedMessage('You do not have permission.', { since: debug });
});

test('staff reload clears stale worksite gear for another player without taking personal items', async ({
  player, createPlayer, server, signal,
}) => {
  const admin = await createPlayer();
  await admin.makeOp();
  // A stale service item may survive a previous shift. Exercise Paper's real
  // persistent data mapping in the offhand and storage, outside an active zone.
  const replace = (slot, item) => server.execute(`minecraft:item replace entity ${player.username} ${slot} with ${item}`);
  const marked = 'minecraft:iron_nugget[minecraft:custom_data={PublicBukkitValues:{"arcfarms:worksite_service_item":1}}]';
  replace('inventory.0', 'minecraft:iron_nugget[minecraft:custom_data={PublicBukkitValues:{' +
    '"arcfarms:worksite_service_item":1,"arcfarms:worksite_activity":"LUMBER","arcfarms:worksite_zone":"sawmill",' +
    '"arcfarms:worksite_sequence":4L,"arcfarms:worksite_objective":2L,"arcfarms:worksite_role":"belt",' +
    '"arcfarms:worksite_item_id":"belt-1"}}]');
  replace('weapon.offhand', marked);
  replace('hotbar.0', 'minecraft:iron_nugget 3');
  replace('hotbar.1', 'minecraft:iron_nugget[minecraft:custom_data={PublicBukkitValues:{"other:worksite_service_item":1}}] 2');

  const slots = () => player.bot.inventory.slots;
  const gear = () => slots()[9]?.name === 'iron_nugget' && slots()[45]?.name === 'iron_nugget';
  const personal = () => slots().slice(36, 38).map(item => [item?.name, item?.count]);
  const nuggetCount = () => slots().reduce((n, item) => n + (item?.name === 'iron_nugget' ? item.count : 0), 0);
  const expected = [['iron_nugget', 3], ['iron_nugget', 2]];
  await waitUntil(() => gear() && slots()[36]?.count === 3 && slots()[37]?.count === 2, { signal });
  assert.equal(nuggetCount(), 7);
  const denied = player.getMessageBufferIndex();
  player.chat('/arcfarms reload');
  await expect(player).toHaveReceivedMessage('You do not have permission.', { since: denied });
  assert.ok(gear(), 'A denied reload removed worksite items');
  assert.deepEqual(personal(), expected);

  const log = () => readFile(join(process.env.SERVER_DIR, 'logs/latest.log'), 'utf8');
  const before = (await log()).length;
  const allowed = admin.getMessageBufferIndex();
  admin.chat('/arcfarms reload');
  await expect(admin).toHaveReceivedMessage('ArcFarms configuration and locales reloaded.', { since: allowed });
  await waitUntil(() => !slots()[9] && !slots()[45], {
    signal, timeout: 5000, message: 'A completed reload left service items in storage or offhand',
  });
  assert.deepEqual(personal(), expected);
  assert.equal(nuggetCount(), 5);
  await player.rejoin();
  await waitUntil(() => slots()[36]?.count === 3 && slots()[37]?.count === 2, { signal });
  assert.deepEqual(personal(), expected);
  assert.ok(!slots()[9] && !slots()[45], 'Service items reappeared on rejoin');
  assert.equal(nuggetCount(), 5);
  const preserved = player.getMessageBufferIndex();
  server.execute(`minecraft:execute if items entity ${player.username} hotbar.1 ` +
    'minecraft:iron_nugget[minecraft:custom_data~{PublicBukkitValues:{"other:worksite_service_item":1}}] ' +
    `run tellraw ${player.username} {"text":"other-marker-preserved"}`);
  await expect(player).toHaveReceivedMessage('other-marker-preserved', { since: preserved });
  // The old implementation acknowledged reload with a failed save and scheduled a retry.
  const reload = (await log()).slice(before);
  assert.match(reload, /ArcFarms reloaded with/);
  assert.doesNotMatch(reload, /ArcFarms persistence is suspended during reload|Lumber progress awaits durable state/);
});
