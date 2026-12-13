'use strict';

let receiptConfirmationRequired = false;

function receiptFields(receipt) {
  const rows = [
    ['设备名', receipt.deviceName || '未提供'], ['设备类型', receipt.deviceType || '未提供']
  ];
  if (receipt.money != null) rows.push(['账单金额', receipt.money + ' 元']);
  if (receipt.date) rows.push(['消费时间', receipt.date]);
  if (receipt.billOrderNo) rows.push(['订单号', receipt.billOrderNo]);
  return `<dl class="receipt-details">${rows.map(([label, value]) => `<div><dt>${esc(label)}</dt><dd>${esc(value)}</dd></div>`).join('')}</dl>${receipt.deviceCleared === false ? '<p class="fine">服务端已记账，设备记录仍待清理。确认后可继续核对设备。</p>' : ''}`;
}

function updateWaterReceipt(receipt) {
  const settled = receipt.settlementConfirmed !== false;
  lastSettlement = { id: receipt.id, deviceType: receipt.deviceType, billOrderNo: receipt.billOrderNo, uploadAccepted: receipt.uploadAccepted, deviceCleared: receipt.deviceCleared !== false, settlementConfirmed: settled };
  $('sheet-title').textContent = !settled ? waterEndedTitle(receipt.deviceType) : receipt.uploadAccepted && !receipt.billOrderNo ? '消费记录已上传' : '用水账单已结算';
  $('receipt-fields').innerHTML = settled ? receiptFields(receipt) : '';
  $('confirm-receipt').textContent = '标为已读';
}

function showWaterReceipt(receipt) {
  if (!receipt?.id || receiptConfirmationRequired) return;
  sheet('用水回执', '<div id="receipt-fields"></div><p class="fine">实际扣费可在「生活 → 消费账单」查看。</p><p class="form-error" id="receipt-error" role="alert"></p><button class="primary wide" id="confirm-receipt">标为已读</button>', () => {
    updateWaterReceipt(receipt);
    $('confirm-receipt').onclick = async () => {
      const button = $('confirm-receipt');
      receiptConfirmationRequired = true;
      Motion.busy(button, true);
      try {
        life = await Native.call('lifeConfirmReceipt', { id: receipt.id });
        receiptConfirmationRequired = false;
        closeSheet();
        render();
      } catch (error) { if ($('receipt-error')) $('receipt-error').textContent = error.message; }
      finally { receiptConfirmationRequired = false; if (button.isConnected) Motion.busy(button, false); }
    };
  });
}

function maybeShowReceipt() {
  const receipt = life.receipt;
  if (!receipt?.id || !life.connected || document.hidden || !['life', 'water'].includes(route)) return;
  if (life.active && life.active.receiptId !== receipt.id) return;
  if (receipt.id === lastSettlement?.id && (receipt.settlementConfirmed !== false) === lastSettlement.settlementConfirmed) return;
  if (!receiptConfirmationRequired && !InputCompatibility.active() && !$('sheet').open) showWaterReceipt(receipt);
}
