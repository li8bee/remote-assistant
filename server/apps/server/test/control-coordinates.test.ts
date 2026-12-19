import assert from 'node:assert/strict';
import { test } from 'node:test';
import { capturePoint } from '../../web/src/control.js';

test('control coordinates are relative to the visible video and ignore letterbox bars', () => {
  const rect = { left: 10, top: 20, width: 800, height: 400 };
  assert.deepEqual(capturePoint(rect, 500, 1000, 410, 220), { x: 5000, y: 5000 });
  assert.deepEqual(capturePoint(rect, 500, 1000, 310, 20), { x: 0, y: 0 });
  assert.equal(capturePoint(rect, 500, 1000, 100, 220), null);
  assert.equal(capturePoint(rect, 0, 1000, 410, 220), null);
  assert.equal(capturePoint(rect, 500, 1000, NaN, 220), null);
});
