const { test } = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const vm = require('node:vm');

const mac = 'C0:00:00:00:00:01';
function waterScreen() {
  const elements = { sheet: { open: true }, 'water-link': {}, 'water-use': {}, 'water-state': {} };
  const screen = vm.createContext({
    life: { active: { mac, confirmed: true, receiptId: 'settled-order' }, bluetooth: { mac, state: 'ready' } },
    Native: {}, waterEnding: false, lifePolling: false, receiptConfirmationRequired: false, lastSettlement: null, sheetSerial: 1,
    $: id => elements[id], esc: String, sheet() {}, render() {}, scheduleContentRefresh() {}, maybeShowReceipt() {}
  });
  for (const file of ['view.js', 'devices.js']) {
    const source = require.resolve('../app/src/main/assets/frontend/pages/life/' + file);
    vm.runInContext(fs.readFileSync(source, 'utf8'), screen, { filename: source });
  }
  return { screen, elements };
}

test('蓝牙断开只能确认链路断开，恢复的订单仍可核对', () => {
  const { screen } = waterScreen();
  assert.match(screen.waterStatus(), /设备正在使用/);
  screen.life.bluetooth.state = 'disconnected';
  const lost = screen.waterStatus();
  assert.match(lost, /水表蓝牙已断开/);
  assert.match(lost, /用水状态待核对/);
  assert.doesNotMatch(lost, /设备正在使用|已停止用水/);
  delete screen.life.bluetooth;
  assert.doesNotMatch(screen.waterStatus(), /蓝牙已断开|设备正在使用/);
});

test('结束命令还在等待结算时，打开的设备面板也显示新的停水回执', async () => {
  const { screen, elements } = waterScreen();
  screen.showMachine(mac, 'shower');
  screen.waterEnding = true;
  screen.Native.call = async () => ({ active: { mac, stopped: true }, bluetooth: { mac, state: 'unconfirmed' } });
  await screen.pollLifeState();
  assert.match(elements['water-use'].textContent, /已停止用水/);
  assert.match(elements['water-link'].textContent, /断开待确认/);
  assert.match(screen.waterStatus(), /结算待核对/);
  assert.doesNotMatch(screen.waterStatus(), /已断开|已结算/);
});

test('结束操作返回后，迟到的状态轮询不恢复旧订单', async () => {
  const { screen } = waterScreen();
  const old = screen.life;
  let answer;
  screen.Native.call = () => new Promise(resolve => { answer = resolve; });
  const pending = screen.pollLifeState();
  screen.life = { active: null, bluetooth: { mac, state: 'disconnected' } };
  answer(old);
  await pending;
  assert.equal(screen.life.active, null);
  assert.match(screen.waterStatus(), /水表蓝牙已断开/);
});

test('账单返回时显示回执，并保留水表仍在使用的读数', async () => {
  const { screen } = waterScreen();
  screen.showMachine(mac, 'shower');
  screen.waterEnding = true;
  const receipt = { id: 'settled-order', money: '1.20' };
  screen.Native.call = async method => {
    assert.equal(method, 'lifeStatus');
    return { active: { mac, confirmed: true, recorded: true }, bluetooth: { mac, state: 'ready' }, receipt };
  };
  let shown;
  screen.showWaterReceipt = value => { shown = value; };
  await screen.pollLifeState();
  assert.equal(shown, receipt);
  assert.match(screen.waterStatus(), /官方已记账，水表仍报告使用中/);
  assert.match(screen.waterStatus(), /水表蓝牙已连接/);
  assert.doesNotMatch(screen.waterStatus(), /用水已结束/);
});

test('设备操作面板只为选定水表的可启动读数提供开始按钮', () => {
  const { screen } = waterScreen();
  screen.life.active = null;
  let html;
  screen.sheet = (_title, value) => { html = value; };
  for (const meter of ['unverified', 'in_use', 'pending_bill', 'fault', 'unknown', 'idle']) {
    screen.life.bluetooth = { mac, state: 'ready', meter, canStart: meter === 'idle' };
    screen.showMachine(mac, 'shower');
    assert.equal(html.includes('id="start-water"'), meter === 'idle');
  }
  screen.showMachine('C0:00:00:00:00:02', 'shower');
  assert.equal(html.includes('id="start-water"'), false);
});

test('断连后重开旧订单只读同一台表，表已空闲即可再次开始并保留上一笔回执', async () => {
  const { screen } = waterScreen();
  screen.life.bluetooth.state = 'disconnected';
  const receipt = { id: 'settled-order', settlementConfirmed: false };
  const calls = [];
  let panel;
  screen.sheet = (_title, html) => { panel = html; };
  screen.Native.call = async (method, args) => {
    calls.push([method, args.mac]);
    return { message: '水表已停止用水', life: {
      connected: true, active: null, receipt, bluetooth: { mac, state: 'ready', meter: 'idle', canStart: true }
    } };
  };
  await screen.deviceDetail(mac, 'shower');
  assert.deepEqual(calls, [['lifeConnect', mac]]);
  assert.match(panel, /id="start-water"/);
  assert.equal(screen.life.receipt, receipt);
});

test('会话失效后空闲水表显示续登入口，仍可读取状态', () => {
  const { screen } = waterScreen();
  screen.life = { connected: true, active: null, authExpired: true, bluetooth: { mac, state: 'ready', meter: 'idle', canStart: false } };
  let panel;
  screen.sheet = (_title, html) => { panel = html; };
  screen.showMachine(mac, 'shower');
  assert.match(panel, /life-reauth/);
  assert.match(panel, /connect-water/);
  assert.doesNotMatch(panel, /id="start-water"/);
  assert.match(screen.waterStatus(), /重新登录趣智校园/);
});

test('留给官方处理的订单可以重新读表，不会提供关阀、重复结算或开始按钮', async () => {
  const { screen } = waterScreen();
  screen.life.bluetooth.state = 'disconnected';
  const calls = [];
  let panel;
  screen.sheet = (_title, html) => { panel = html; };
  screen.Native.call = async (method, args) => {
    calls.push([method, args.mac]);
    return { life: screen.life };
  };
  const recoveries = ['awaiting_bill', 'official_cleanup', 'record_changed', 'unverified_record'];
  for (const recovery of recoveries) {
    screen.life.active = { mac, stopped: true, manualRead: true, recovery };
    assert.match(screen.waterStatus(), /重新读取水表/);
    assert.doesNotMatch(screen.waterStatus(), /life-end-active/);
    await screen.deviceDetail(mac, 'shower');
    assert.match(panel, /id="connect-water"/);
    assert.doesNotMatch(panel, /id="end-water"|id="start-water"/);
  }
  assert.deepEqual(calls, recoveries.map(() => ['lifeConnect', mac]));
});
