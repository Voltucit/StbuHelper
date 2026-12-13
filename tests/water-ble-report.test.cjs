const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readCatalog, readEvent, report } = require('../tools/water-ble-report.cjs');

test('区分源码声明、已确认应答和用途未知的通知', () => {
  const table = readCatalog('const val CMD_QUERY = 0x23\nconst val CMD_RATE = 0x21');
  const line = s => readEvent('1790000000.123  1021  1032 I StbuWaterDiag: ' + s);
  const result = report(table, [line('op=cmd_35 event=queued'), line('op=cmd_35 event=reply_ok'),
    line('op=cmd_127 event=notification'), line('op=meter event=idle')], true);
  assert.match(result, /0x23 \| 读取水表状态 \| 1 \| 1/);
  assert.match(result, /0x7F \| 现场收到，用途待确认 .* 1 \|/);
  assert.match(result, /水表状态 · 空闲/);
  assert.match(report(table, [], false), /读取水表状态 \| —/);
});

test('只接受小助手定义的事件和单字节指令编号', () => {
  const prefix = '1790000000.000  101  202 I StbuWaterDiag: ';
  for (const data of ['op=cmd_256 event=notification', 'op=cmd_35 event=secret',
    'op=meter event=idle payload=123456', 'op=bill event=123456', 'op=constructor event=abc']) {
    assert.equal(readEvent(prefix + data), null);
  }
  assert.equal(readEvent(prefix.replace('StbuWaterDiag', 'OtherApp') + 'op=meter event=idle'), null);
});
