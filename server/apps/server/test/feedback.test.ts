import assert from 'node:assert/strict';
import { test } from 'node:test';
import { resultMessage } from '../../web/src/control.js';

test('control results must match topic, publisher and outstanding command', () => {
  const topic = 'phone-control-result.v1';
  const packet = (result: string) => new TextEncoder().encode(JSON.stringify({ v: 1, seq: 5, result }));
  const ok = packet('COMPLETED');
  assert.equal(resultMessage(ok, topic, 'phone', 'phone', 5), 'Команда выполнена');
  assert.match(resultMessage(packet('FRAME_MISMATCH'), topic, 'phone', 'phone', 5)!, /кадра/);
  assert.equal(resultMessage(ok, 'phone-control.v1', 'phone', 'phone', 5), null);
  assert.equal(resultMessage(ok, topic, 'viewer', 'phone', 5), null);
  assert.equal(resultMessage(ok, topic, 'phone', 'phone', 6), null);
  for (const data of [packet('__proto__'), packet('UNKNOWN'), new Uint8Array(257), new Uint8Array([0])]) {
    assert.equal(resultMessage(data, topic, 'phone', 'phone', 5), null);
  }
});
