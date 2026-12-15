'use strict';

const AppUpdates = (() => {
  let checking = false;
  let pendingVersion = '';

  function parts(value) {
    const match = /^v?(\d+)\.(\d+)\.(\d+)$/i.exec(value || '');
    if (!match) return null;
    const numbers = match.slice(1).map(Number);
    return numbers.every(Number.isSafeInteger) ? numbers : null;
  }

  function showIfReady() {
    if (!pendingVersion || document.hidden || $('sheet').open || InputCompatibility.active() ||
        receiptConfirmationRequired || life.active || ['life', 'water', 'settings'].includes(route) ||
        document.activeElement?.matches('input, textarea, select')) return;

    const version = pendingVersion;
    pendingVersion = '';
    const packageType = Native.ios ? 'IPA' : 'APK';
    sheet(`发现新版本 v${version}`, `
      <p>当前版本为 ${esc(appInfo.versionName)}。可前往 GitHub 查看更新内容，手动下载 ${packageType}。</p>
      <div class="form-actions">
        <button class="secondary" id="update-later">稍后再说</button>
        <button class="primary" id="view-release">查看更新</button>
      </div>`, () => {
      $('update-later').onclick = closeSheet;
      const button = $('view-release');
      button.onclick = async () => {
        Motion.busy(button, true);
        try {
          await Native.call('openAppRelease');
          if (button.isConnected) closeSheet();
        } catch (_) {
          toast('无法打开 GitHub，请检查浏览器是否可用');
        } finally {
          if (button.isConnected) Motion.busy(button, false);
        }
      };
    });
  }

  async function check() {
    const current = parts(appInfo.versionName);
    if (!current || checking || !(Native.android || Native.ios)) return;
    checking = true;
    try {
      const { tag } = await Native.call('checkAppUpdate');
      const latest = parts(tag);
      if (!latest) return;
      const index = latest.findIndex((value, i) => value !== current[i]);
      if (index >= 0 && latest[index] > current[index]) {
        pendingVersion = latest.join('.');
        showIfReady();
      }
    } catch (_) {
      // Offline startup and campus sync must work even if GitHub is unreachable.
    } finally {
      checking = false;
    }
  }

  $('sheet').addEventListener('close', showIfReady);
  return { check, showIfReady };
})();
