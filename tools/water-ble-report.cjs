'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { spawn, execFileSync } = require('node:child_process');
const { createInterface } = require('node:readline');
const { parseArgs } = require('node:util');

const controller = path.resolve(__dirname, '../app/src/main/java/com/hualala/linyu/ble/BleController.kt');
const usage = [
  'node tools/water-ble-report.cjs',
  'node tools/water-ble-report.cjs --seconds 120 [--package cn.stbu.helper] [--serial ID] [--out report.md]',
  'node tools/water-ble-report.cjs --since 1790000000.000 [--package cn.stbu.helper] [--out report.md]',
  '默认只读取源码。--seconds 观察新事件，--since 从手机指定的 Unix 时间读取仍在日志缓冲区内的事件。'
].join('\n');
const titles = new Map(Object.entries({
  QUERY: '读取水表状态', RATE: '下发官方费率并请求开水', CLOSE: '请求结束用水',
  COLLECT: '采集待结算记录', WRITE_BACK: '写回官方结算回执'
}));
const commandEvents = ['queued', 'reply_ok', 'reply_rejected', 'no_reply', 'invalid_frame', 'link_lost', 'not_sent', 'notification'];
const stages = {
  connect: ['requested', 'connected', 'failed'], discovery: ['discovered', 'failed'],
  subscribe: ['requested', 'ready', 'failed'], disconnect: ['requested', 'callback', 'confirmed', 'unconfirmed'],
  meter: ['unverified', 'idle', 'in_use', 'pending_bill', 'fault', 'unknown'],
  bill: ['matched', 'upload_accepted'], order: ['finished'], auth: ['expired', 'renewed'],
  review: ['awaiting_bill', 'official_cleanup', 'record_changed', 'unverified_record']
};
const labels = {
  connect: '建立连接', discovery: '发现服务', subscribe: '订阅通知', disconnect: '释放连接',
  meter: '水表状态', bill: '账单', order: '本机订单', review: '待核对', auth: '趣智校园会话',
  expired: '官方确认已失效', renewed: '同账号续登成功',
  requested: '已请求', connected: '已连接', failed: '失败', discovered: '收到服务发现回调',
  ready: '订阅就绪', callback: '收到断开回调', confirmed: '已确认断开', unconfirmed: '断开待确认',
  unverified: '读数待确认', idle: '空闲', in_use: '使用中', pending_bill: '有待结算记录',
  fault: '故障', unknown: '未知状态', matched: '匹配到官方账单', upload_accepted: '官方接受上传',
  finished: '旧订单已结束', awaiting_bill: '等待官方账单', official_cleanup: '等待官方设备清理',
  record_changed: '记录已变化', unverified_record: '记录归属待确认'
};

function readCatalog(source) {
  const entries = [...source.matchAll(/^\s*const\s+val\s+CMD_(\w+)\s*=\s*(0x[0-9a-f]+|\d+)\b/gim)];
  if (!entries.length) throw Error('源码中未找到命令声明');
  return new Map(entries.map(([, name, code]) => [Number(code), name]));
}

function readEvent(line) {
  const m = line.match(/^\s*(\d+\.\d+)\s+\d+\s+\d+\s+I\s+StbuWaterDiag\s*:\s+op=(\w+) event=(\w+)\s*$/);
  if (!m) return null;
  const [, time, op, event] = m;
  const code = /^cmd_(\d{1,3})$/.exec(op);
  if (code) {
    if (+code[1] > 255 || !commandEvents.includes(event)) return null;
    return { time: Number(time), op: 'command', code: Number(code[1]), event };
  }
  return Object.hasOwn(stages, op) && stages[op].includes(event) ? { time: Number(time), op, event } : null;
}

function report(catalog, events, captured) {
  const lines = ['# 水表蓝牙操作表', '', captured ? '本轮记录到 ' + events.length + ' 个小助手诊断事件。' : '来源为当前工作区源码。', ''];
  const observed = new Set(events.filter(e => e.op === 'command').map(e => e.code));
  const codes = [...new Set([...catalog.keys(), ...observed])].sort((a, b) => a - b);
  lines.push('| 指令码 | 用途 | 已排队 | 成功应答 | 拒绝应答 | 无应答 | 坏帧 | 链路中断 | 未发出 | 非请求通知 |',
    '| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |');
  for (const code of codes) {
    const name = catalog.get(code);
    const counts = commandEvents.map(outcome => captured ? events.filter(e => e.op === 'command' && e.code === code && e.event === outcome).length : '—');
    lines.push('| 0x' + code.toString(16).toUpperCase().padStart(2, '0') + ' | ' +
      (name ? (titles.get(name) || name) : '现场收到，用途待确认') + ' | ' + counts.join(' | ') + ' |');
  }
  if (captured) {
    lines.push('', '已排队包含首片已提交及提交时异常、可能已送达的情况。开水成功需结合设备应答和新读到的“使用中”。零表示本次未观察到。', '', '## 握手、状态与账单', '');
    const transitions = events.filter(e => e.op !== 'command');
    let last = '';
    for (const e of transitions) {
      const label = labels[e.op] + ' · ' + labels[e.event];
      if (label !== last) lines.push('- +' + (e.time - events[0].time).toFixed(1) + ' 秒　' + label);
      last = label;
    }
    if (!transitions.length) lines.push('本段没有握手、读表或账单事件。');
  }
  return lines.join('\n') + '\n';
}

async function main() {
  const { values } = parseArgs({ options: {
    package: { type: 'string', default: 'cn.stbu.helper' }, serial: { type: 'string' },
    seconds: { type: 'string' }, since: { type: 'string' }, out: { type: 'string' }, help: { type: 'boolean' }
  } });
  if (values.help) { console.log(usage); return; }
  const catalog = readCatalog(fs.readFileSync(controller, 'utf8'));
  const live = values.seconds !== undefined;
  const captured = live || values.since !== undefined;
  if ((live && (!/^\d+$/.test(values.seconds) || +values.seconds < 1 || +values.seconds > 3600)) ||
      (values.since !== undefined && !/^\d{10}(?:\.\d{1,9})?$/.test(values.since)) ||
      !/^cn\.stbu\.helper(?:\.[a-zA-Z0-9_]+)*$/.test(values.package)) throw Error(usage);
  const events = [];
  if (captured) {
    const target = values.serial ? ['-s', values.serial] : ['-d'];
    const adb = (...args) => execFileSync('adb', [...target, ...args], { encoding: 'utf8', windowsHide: true }).trim();
    const packages = adb('shell', 'pm', 'list', 'packages', '-U', values.package);
    const entry = packages.split(/\r?\n/).map(s => /^package:(\S+)\s+uid:(\d+)$/.exec(s.trim())).find(m => m && m[1] === values.package);
    if (!entry) throw Error('手机上没有指定的小助手包。测试包请传 --package。');
    const since = values.since || adb('shell', 'date', '+%s.%N');
    if (!/^\d{10}(?:\.\d{1,9})?$/.test(since)) throw Error('未取得手机时间');
    const args = [...target, 'logcat', '-b', 'main', '-v', 'epoch', '--uid=' + entry[2], '-T', since, '-s', 'StbuWaterDiag:I', '*:S'];
    if (!live) args.splice(target.length + 1, 0, '-d');
    const output = live && values.out ? fs.openSync(values.out, 'wx') : undefined;
    const checkpoint = note => {
      if (output === undefined) return;
      const content = Buffer.from(report(catalog, events, true) + '\n' + note + '\n');
      fs.writeSync(output, content, 0, content.length, 0);
      fs.ftruncateSync(output, content.length);
    };
    checkpoint('正在观察。');
    const child = spawn('adb', args, { stdio: ['ignore', 'pipe', 'inherit'], windowsHide: true });
    const input = createInterface({ input: child.stdout });
    input.on('line', line => {
      const event = readEvent(line);
      if (event && event.time >= Math.floor(Number(since) * 1000) / 1000) {
        events.push(event);
        checkpoint('正在观察。');
      }
    });
    let timedOut = false;
    let timer;
    try {
      if (live) timer = setTimeout(() => { timedOut = true; child.kill(); }, +values.seconds * 1000);
      await new Promise((resolve, reject) => {
        child.once('error', reject);
        child.once('close', code => timedOut || (!live && code === 0) ? resolve() : reject(Error('ADB 日志读取中断，请检查 USB 和调试授权')));
      });
      checkpoint('观察结束。');
    } catch (error) {
      checkpoint('ADB 提前中断。此报告保留中断前已观测到的事件。');
      throw error;
    } finally { clearTimeout(timer); input.close(); if (output !== undefined) fs.closeSync(output); }
    if (output !== undefined) return;
  }
  const content = report(catalog, events, captured);
  if (values.out) fs.writeFileSync(values.out, content, { encoding: 'utf8', flag: 'wx' });
  else process.stdout.write(content);
}

module.exports = { readCatalog, readEvent, report };
if (require.main === module) main().catch(error => { console.error(error.message); process.exitCode = 1; });
