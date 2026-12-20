import { test, expect } from '@drownek/plugwright';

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
