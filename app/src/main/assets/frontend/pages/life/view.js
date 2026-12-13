'use strict';

function sameDevice(a, b) { return !!a && !!b && String(a).replace(/[:-]/g, '').toUpperCase() === String(b).replace(/[:-]/g, '').toUpperCase(); }

function waterName(kind) { return kind === 'drinking' ? '饮水' : '洗澡'; }
function waterEndedTitle(deviceType) {
  return deviceType === '洗澡' || deviceType === '饮水' ? `${deviceType}已结束` : '用水已结束';
}

function waterLinkState(mac) {
  return sameDevice(life.bluetooth?.mac, mac) ? life.bluetooth.state : null;
}

function waterMeter(mac) {
  return sameDevice(life.bluetooth?.mac, mac) && life.bluetooth.state === 'ready' ? life.bluetooth.meter : null;
}

function waterFrameText(mac) {
  const link = life.bluetooth;
  if (!sameDevice(link?.mac, mac) || link.state !== 'ready' || !Number.isInteger(link.statusBytes) || !Number.isInteger(link.stateCode)) return '';
  const fault = Number.isInteger(link.faultCode) ? ` · 故障位 ${link.faultCode}` : '';
  return `状态应答 ${link.statusBytes} 字节 · 用水状态 ${link.stateCode}${fault}`;
}

function waterReadIssue(mac) {
  if (!sameDevice(life.bluetooth?.mac, mac)) return '';
  switch (life.bluetooth.readIssue) {
    case 'invalid_frame': return '水表应答未通过帧校验';
    case 'device_rejected': return '水表未接受本次状态查询';
    case 'unsupported_layout': return '水表应答的状态布局暂不支持';
    case 'no_reply': return '未收到完整的水表应答';
    case 'link_lost': return '读取水表时蓝牙连接中断';
    default: return '';
  }
}

function waterMeterText(meter) {
  switch (meter) {
    case 'idle': return '水表空闲';
    case 'in_use': return '水表正在使用';
    case 'pending_bill': return '水表有待清理的消费记录';
    case 'fault': return '水表报告故障';
    case 'unknown': return '水表返回了尚未识别的状态';
    default: return '等待读取水表状态';
  }
}

function waterLinkText(state) {
  switch (state) {
    case 'ready': return '水表蓝牙已连接';
    case 'connecting': return '正在连接水表蓝牙';
    case 'discovering': return '正在查找水控服务';
    case 'subscribing': return '正在订阅水表通知';
    case 'disconnecting': return '正在等待水表蓝牙断开';
    case 'disconnected': return '水表蓝牙已断开';
    case 'unconfirmed': return '水表蓝牙断开待确认';
    default: return '尚未取得水表蓝牙连接状态';
  }
}

function waterUseText(active, link) {
  if (active.unsent) return '开启指令尚未发送，有计费订单待处理';
  if (active.recovery === 'record_changed') return '水表上的消费记录与本笔不同。请在趣智校园核对，再重新读取水表。';
  if (active.recovery === 'unverified_record') return '重连后发现一笔消费记录，归属待确认。请在趣智校园核对，再重新读取水表。';
  if (active.recovery === 'official_cleanup') return '本笔已记账，上次读表时仍有消费记录。请在趣智校园核对设备清理，再重新读取水表。';
  if (active.recovery === 'awaiting_bill') return '本笔已停水，上次上传结果待确认。小助手会继续核对官方账单，你也可以重新读取水表。';
  if (active.recorded && active.billMatched === false) return active.phase === 'conflict' ? '消费记录已上传，水表当前报告使用中' : '消费记录已上传，正在核对官方账单';
  if (active.phase === 'conflict') return active.recorded ? '官方已记账，水表当前报告使用中' : '本笔已有停水回执，水表当前报告使用中';
  if (active.phase === 'cleared') return '水表已停止用水';
  if (active.phase === 'pending_record') return active.recorded ? '本笔已记账，水表记录待清理' : '设备已停止用水，等待结算';
  if (active.recorded && active.stopped) return '本次用水已结束，账单已结算，水表记录待核对';
  if (active.recorded) return link === 'ready' && active.confirmed ? '官方已记账，水表仍报告使用中' : '官方已记账，用水状态待核对';
  if (active.stopped) return '设备已停止用水，结算待核对';
  if (waterEnding) return '正在核对关阀结果';
  if (link === 'ready' && active.confirmed) return '设备正在使用';
  return '用水状态待核对，请靠近水表';
}

function waterEndLabel(active) {
  if (active.unsent) return '处理计费订单';
  if (active.recorded) return '核对设备';
  return active.stopped ? '核对结算' : '结束并核对结算';
}

function waterStatus() {
  const renew = life.authExpired ? '<div class="alert"><p>趣智校园登录已失效，重新登录后可以继续用水和对账。</p><button class="primary wide" data-action="life-reauth">重新登录趣智校园</button></div>' : '';
  if (life.ratePending) return renew + '<div class="alert"><p>上一笔计费请求尚未确认，请先在趣智校园官方 App 核对。</p><button class="secondary wide" data-action="life-review-rate">我已在官方核对订单</button></div>';
  if (life.active) {
    const link = waterLinkState(life.active.mac);
    const kind = life.active.deviceType === '饮水' ? 'drinking' : 'shower';
    const read = life.active.unsent ? '' : `<button class="secondary wide" data-device="${esc(life.active.mac)}" data-kind="${kind}" ${waterEnding ? 'disabled' : ''}>重新读取水表</button>`;
    const end = life.active.manualRead ? '' : `<button class="danger wide" data-action="life-end-active" ${waterEnding ? 'disabled' : ''}>${waterEndLabel(life.active)}</button>`;
    return renew + `<div class="alert"><p>${waterUseText(life.active, link)}</p><p class="fine">${waterLinkText(link)}</p><p class="pre-deduct">${life.active.preDeductMoney != null ? '预扣金额：¥ ' + esc(life.active.preDeductMoney) : '预扣金额未提供'}</p>${read}${end}</div>`;
  }
  if (life.bluetooth?.mac) {
    const state = life.bluetooth.state;
    const action = state === 'ready' ? '断开连接' : state === 'unconfirmed' ? '核对蓝牙断开' : '';
    return renew + `<div class="connection-note"><p>${waterLinkText(state)}</p>${action ? `<button class="danger wide" data-action="life-end-active" ${waterEnding ? 'disabled' : ''}>${action}</button>` : ''}</div>`;
  }
  return renew;
}

function settlementView() {
  const receipt = life.receipt || lastSettlement;
  if (!receipt) return '';
  const message = receipt.settlementConfirmed === false ? `${waterEndedTitle(receipt.deviceType)}，实际扣费可在消费账单查看`
    : receipt.uploadAccepted && !receipt.billOrderNo ? '消费记录已上传，金额以官方账单为准' : receipt.deviceCleared === false ? '已记账，设备记录待清理' : receipt.balancePending ? '用水已结束，余额可稍后刷新' : '用水已结算，明细可在消费账单查看';
  return `<section class="settlement-note"><h3>用水回执</h3><p>${message}</p>${life.receipt ? '<button class="text-button" data-action="life-water-receipt">查看回执</button>' : ''}</section>`;
}

function lifeView() {
  const waterAvailable = !Native.ios;
  const waterEntries = waterAvailable ? `<div class="water-entry-group"><button class="water-entry" data-action="water-shower">${icon('shower')}<span>洗澡</span></button><button class="water-entry" data-action="water-drinking">${icon('drinking')}<span>饮水</span></button></div>` : '<p class="fine">iOS 可查询钱包和账单。洗澡、饮水请使用趣智校园官方 App。</p>';
  if (!life.connected) return waterEntries + '<button class="secondary wide" data-action="life-login">连接趣智校园</button>';
  const balance = lifeSnapshot?.wallet?.money;
  return `${waterStatus()}${waterEntries}
    <div class="section-row"><h2>钱包余额</h2><div class="wallet-actions"><button class="text-button" data-action="life-refresh" ${lifeRefreshing ? 'disabled aria-busy="true" data-pending' : ''}>刷新余额</button><button class="primary" data-action="life-recharge" ${rechargeLaunching ? 'disabled aria-busy="true" data-pending' : ''}>充值</button></div></div><div class="progress-copy"><span class="muted">趣智校园钱包</span><strong>${balance != null && String(balance).trim() && Number.isFinite(Number(balance)) ? '¥ ' + esc(balance) : '—'}</strong></div>${lifeSnapshot?.updatedAt ? `<p class="fine">更新于 ${esc(new Date(lifeSnapshot.updatedAt).toLocaleString('zh-CN'))}</p>` : ''}
    <p class="fine">支付宝充值，返回后刷新余额。支付前请核对学校和账号。</p>${settlementView()}<div class="section-row"><h2>消费记录</h2></div><div class="menu-list">${menu('消费账单', '按月份查询', 'life-bills')}</div>`;
}

function waterView() {
  if (!life.connected) return `<button class="text-button subpage-back" data-action="life">返回生活</button>${empty('连接趣智校园', '登录后查看并绑定' + waterName(waterKind) + '机器。', 'life-login', '连接账号')}`;
  const devices = (life.devices || []).filter(device => device.kind === waterKind), name = waterName(waterKind);
  return `<button class="text-button subpage-back" data-action="life">返回生活</button>${waterStatus()}<div class="section-row"><h2>已绑定的机器</h2>${devices.length ? `<button class="text-button" data-action="scan-${waterKind}">扫码添加</button>` : ''}</div>
    ${devices.length ? `<div class="menu-list">${devices.map(device => {
      const active = sameDevice(life.active?.mac, device.mac), link = waterLinkState(device.mac);
      const label = active && life.active.stopped ? '本笔已停水' : link === 'ready' ? waterMeterText(waterMeter(device.mac)) : link ? waterLinkText(link) : active ? '有使用记录' : '';
      return `<button class="menu-item" data-device="${esc(device.mac)}" data-kind="${waterKind}"><span>${esc(device.name)}<small>${esc(device.mac)}${label ? ' · ' + label : ''}</small></span><span class="device-operation">${active || (link && link !== 'disconnected') ? '查看' : '连接'}</span></button>`;
    }).join('')}</div>` : `<p class="fine">还没有绑定${name}设备。</p><button class="primary wide" data-action="scan-${waterKind}">扫码添加绑定</button>`}
    <button class="text-button wide" data-action="bind-${waterKind}">从附近设备添加</button>${settlementView()}`;
}
