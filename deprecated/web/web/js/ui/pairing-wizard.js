// Android 11+ Wireless Debugging 6-Digit Pairing & Connection Wizard

import { api } from './api.js';
import { ICONS } from './icons.js';

export class PairingWizard {
  constructor({ backdropEl, toast, onConnected, onOpenChange }) {
    this.backdropEl = backdropEl;
    this.toast = toast;
    this.onConnected = onConnected;
    this.onOpenChange = onOpenChange;
    this.isOpen = false;
    this.step = 1; // 1 = pair, 2 = connect
    this.mdnsServices = [];
    this.pairedHost = '';
    this.busy = false;

    this._render();
    this._bindEvents();
  }

  updateMdnsServices(services = []) {
    this.mdnsServices = Array.isArray(services) ? services : [];
    if (this.isOpen) {
      this._renderMdnsChips();
    }
  }

  open(prefill = {}) {
    this.isOpen = true;
    this.step = prefill.step === 2 ? 2 : 1;
    this.pairedHost = prefill.host || '';
    this._setError('');

    const pairHostInput = this.backdropEl.querySelector('#wiz-pair-host');
    const pairPortInput = this.backdropEl.querySelector('#wiz-pair-port');
    const pairCodeInput = this.backdropEl.querySelector('#wiz-pair-code');
    const connHostInput = this.backdropEl.querySelector('#wiz-conn-host');
    const connPortInput = this.backdropEl.querySelector('#wiz-conn-port');

    // Auto-fill from explicit prefill or first discovered mDNS pairing service
    const discoveredPairing = this.mdnsServices.find((s) => s.type === 'pairing');
    const discoveredConnect = this.mdnsServices.find((s) => s.type === 'connect');

    pairHostInput.value = prefill.host || discoveredPairing?.addresses?.[0] || discoveredPairing?.host || '';
    pairPortInput.value = prefill.port ? String(prefill.port) : (discoveredPairing?.port ? String(discoveredPairing.port) : '');
    pairCodeInput.value = '';

    connHostInput.value = prefill.host || discoveredConnect?.addresses?.[0] || discoveredConnect?.host || '';
    connPortInput.value = discoveredConnect?.port ? String(discoveredConnect.port) : '';

    this._syncStepView();
    this._renderMdnsChips();
    this.backdropEl.classList.add('is-open');
    this.backdropEl.setAttribute('aria-hidden', 'false');
    this.onOpenChange?.(true);

    // Trigger background mDNS refresh so pairing/connect ports appear immediately
    api.refreshMdns()
      .then((res) => {
        if (Array.isArray(res?.services)) {
          this.updateMdnsServices(res.services);
          if (!pairHostInput.value) {
            const firstPair = res.services.find((s) => s.type === 'pairing');
            if (firstPair) {
              pairHostInput.value = firstPair.addresses?.[0] || firstPair.host || '';
              pairPortInput.value = String(firstPair.port || '');
            }
          }
        }
      })
      .catch(() => {});
  }

  close() {
    if (!this.isOpen) return;
    this.isOpen = false;
    this.backdropEl.classList.remove('is-open');
    this.backdropEl.setAttribute('aria-hidden', 'true');
    this.onOpenChange?.(false);
  }

  _render() {
    this.backdropEl.innerHTML = `
      <div class="modal-card" role="dialog" aria-modal="true" aria-labelledby="wizard-title">
        <div class="modal-header">
          <h2 id="wizard-title">${ICONS.wifi} <span>无线调试配对向导</span></h2>
          <button type="button" class="icon-btn" id="wiz-close-btn" aria-label="关闭向导">
            ${ICONS.close}
          </button>
        </div>

        <div class="modal-body">
          <div class="wizard-steps">
            <div class="wizard-step-pill is-current" id="wiz-pill-1">
              <span class="wizard-step-num">1</span>
              <span>6位配对码配对</span>
            </div>
            <div class="wizard-step-pill" id="wiz-pill-2">
              <span class="wizard-step-num">2</span>
              <span>建立无线连接</span>
            </div>
          </div>

          <div class="wizard-error" id="wiz-error" hidden></div>

          <!-- Step 1: Pair -->
          <form id="wiz-step1-form" class="setting-group">
            <div class="wizard-guide-box">
              <strong>在 Android 11+ 手机上打开无线配对：</strong>
              <ol>
                <li>确保手机与 PICO Space Pro 连接在<strong>同一局域网 Wi-Fi</strong></li>
                <li>进入手机 <strong>设置 → 开发者选项 → 无线调试</strong> 并开启</li>
                <li>点击<strong>「使用配对码配对设备」</strong>，查看弹出窗口中的 IP、端口与 6 位配对码</li>
              </ol>
            </div>

            <div id="wiz-mdns-pair-wrap" hidden>
              <div class="form-label" style="margin-bottom: 6px;">局域网自动发现的待配对手机（点击自动填入）：</div>
              <div class="mdns-chip-list" id="wiz-mdns-pair-chips"></div>
            </div>

            <div class="form-grid-2">
              <div class="form-field">
                <label class="form-label" for="wiz-pair-host">手机 IP 地址</label>
                <input id="wiz-pair-host" class="input-field tabular-nums" type="text" placeholder="例如 192.168.1.88" required />
              </div>
              <div class="form-field">
                <label class="form-label" for="wiz-pair-port">配对端口</label>
                <input id="wiz-pair-port" class="input-field tabular-nums" type="number" min="1" max="65535" placeholder="例如 37845" required />
              </div>
            </div>

            <div class="form-field">
              <label class="form-label" for="wiz-pair-code">6 位 WLAN 配对码</label>
              <input id="wiz-pair-code" class="input-field code-input" type="text" inputmode="numeric" maxlength="6" placeholder="000000" required />
            </div>

            <div style="display:flex; justify-content:space-between; align-items:center; gap:10px; margin-top:4px;">
              <button type="button" class="btn btn-ghost btn-sm" id="wiz-skip-btn">已配对过？直接连接</button>
              <button type="submit" class="btn btn-primary" id="wiz-pair-submit">
                <span>开始配对</span>
                ${ICONS.chevronRight}
              </button>
            </div>
          </form>

          <!-- Step 2: Connect -->
          <form id="wiz-step2-form" class="setting-group" hidden>
            <div class="wizard-guide-box">
              <strong>配对完成！接下来连接无线调试主端口：</strong>
              <ol>
                <li>返回手机<strong>「无线调试」</strong>主页面</li>
                <li>查看页面顶部<strong>「IP 地址和端口」</strong>（注意：此端口与配对端口不同）</li>
                <li>下方如已自动发现，直接点击<strong>「连接并立即镜像」</strong>即可</li>
              </ol>
            </div>

            <div id="wiz-mdns-conn-wrap" hidden>
              <div class="form-label" style="margin-bottom: 6px;">局域网已发现无线调试端口（点击自动填入）：</div>
              <div class="mdns-chip-list" id="wiz-mdns-conn-chips"></div>
            </div>

            <div class="form-grid-2">
              <div class="form-field">
                <label class="form-label" for="wiz-conn-host">手机 IP 地址</label>
                <input id="wiz-conn-host" class="input-field tabular-nums" type="text" placeholder="例如 192.168.1.88" required />
              </div>
              <div class="form-field">
                <label class="form-label" for="wiz-conn-port">连接端口</label>
                <input id="wiz-conn-port" class="input-field tabular-nums" type="number" min="1" max="65535" placeholder="例如 41235" required />
              </div>
            </div>

            <div class="form-field">
              <label class="form-label" for="wiz-conn-alias">设备备注名（可选）</label>
              <input id="wiz-conn-alias" class="input-field" type="text" placeholder="例如 我的主力手机" maxlength="32" />
            </div>

            <div style="display:flex; justify-content:space-between; align-items:center; gap:10px; margin-top:4px;">
              <button type="button" class="btn btn-ghost btn-sm" id="wiz-back-btn">
                ${ICONS.chevronLeft} <span>返回配对</span>
              </button>
              <button type="submit" class="btn btn-primary" id="wiz-conn-submit">
                ${ICONS.play} <span>连接并立即镜像</span>
              </button>
            </div>
          </form>
        </div>
      </div>
    `;
  }

  _bindEvents() {
    this.backdropEl.addEventListener('click', (e) => {
      if (e.target === this.backdropEl) this.close();
    });
    this.backdropEl.querySelector('#wiz-close-btn').addEventListener('click', () => this.close());

    this.backdropEl.querySelector('#wiz-skip-btn').addEventListener('click', () => {
      this.step = 2;
      this._setError('');
      this._syncStepView();
      this._refreshAndAutoFillConnect();
    });

    this.backdropEl.querySelector('#wiz-back-btn').addEventListener('click', () => {
      this.step = 1;
      this._setError('');
      this._syncStepView();
    });

    // Only allow numeric digits in pairing code
    const codeInput = this.backdropEl.querySelector('#wiz-pair-code');
    codeInput.addEventListener('input', () => {
      codeInput.value = codeInput.value.replace(/\D/g, '').slice(0, 6);
    });

    // Step 1 Submit: POST /api/pair
    this.backdropEl.querySelector('#wiz-step1-form').addEventListener('submit', async (e) => {
      e.preventDefault();
      if (this.busy) return;

      const host = this.backdropEl.querySelector('#wiz-pair-host').value.trim();
      const port = Number(this.backdropEl.querySelector('#wiz-pair-port').value.trim());
      const code = codeInput.value.trim();

      if (!host || !port || code.length !== 6) {
        this._setError('请完整填写手机 IP、配对端口以及 6 位配对码');
        return;
      }

      this._setBusy(true);
      this._setError('');
      try {
        await api.pair({ host, port, code });
        this.pairedHost = host;
        this.toast.success('无线调试配对成功，正在探测连接端口…');
        this.step = 2;
        this.backdropEl.querySelector('#wiz-conn-host').value = host;
        this._syncStepView();
        await this._refreshAndAutoFillConnect(host);
      } catch (err) {
        this._setError(err.message || '配对失败，请确认 6 位配对码未过期且手机在同一局域网');
      } finally {
        this._setBusy(false);
      }
    });

    // Step 2 Submit: POST /api/connect
    this.backdropEl.querySelector('#wiz-step2-form').addEventListener('submit', async (e) => {
      e.preventDefault();
      if (this.busy) return;

      const host = this.backdropEl.querySelector('#wiz-conn-host').value.trim();
      const port = Number(this.backdropEl.querySelector('#wiz-conn-port').value.trim());
      const alias = this.backdropEl.querySelector('#wiz-conn-alias').value.trim();

      if (!host || !port) {
        this._setError('请填写无线调试主页面的 IP 地址与连接端口');
        return;
      }

      this._setBusy(true);
      this._setError('');
      try {
        const result = await api.connect({ host, port, alias });
        this.toast.success('无线连接成功，正在启动空间镜像');
        this.close();
        this.onConnected?.(result);
      } catch (err) {
        this._setError(err.message || '连接失败，请核对无线调试主页面端口是否已变化');
      } finally {
        this._setBusy(false);
      }
    });
  }

  async _refreshAndAutoFillConnect(preferredHost = '') {
    try {
      const res = await api.refreshMdns();
      if (Array.isArray(res?.services)) {
        this.updateMdnsServices(res.services);
        const match =
          res.services.find((s) => s.type === 'connect' && (s.addresses?.includes(preferredHost) || s.host === preferredHost)) ||
          res.services.find((s) => s.type === 'connect');
        if (match) {
          const hostEl = this.backdropEl.querySelector('#wiz-conn-host');
          const portEl = this.backdropEl.querySelector('#wiz-conn-port');
          if (!hostEl.value) hostEl.value = match.addresses?.[0] || match.host || '';
          if (!portEl.value) portEl.value = String(match.port || '');
        }
      }
    } catch {
      // Non-fatal: user can still enter port manually
    }
  }

  _renderMdnsChips() {
    const pairWrap = this.backdropEl.querySelector('#wiz-mdns-pair-wrap');
    const pairChips = this.backdropEl.querySelector('#wiz-mdns-pair-chips');
    const connWrap = this.backdropEl.querySelector('#wiz-mdns-conn-wrap');
    const connChips = this.backdropEl.querySelector('#wiz-mdns-conn-chips');

    const pairList = this.mdnsServices.filter((s) => s.type === 'pairing');
    const connList = this.mdnsServices.filter((s) => s.type === 'connect');

    pairWrap.hidden = pairList.length === 0;
    pairChips.innerHTML = '';
    for (const svc of pairList) {
      const ip = svc.addresses?.[0] || svc.host;
      const chip = document.createElement('button');
      chip.type = 'button';
      chip.className = 'mdns-chip tabular-nums';
      chip.innerHTML = `${ICONS.wifi} <span>${ip}:${svc.port}</span>`;
      chip.addEventListener('click', () => {
        this.backdropEl.querySelector('#wiz-pair-host').value = ip;
        this.backdropEl.querySelector('#wiz-pair-port').value = String(svc.port);
        this.backdropEl.querySelector('#wiz-pair-code').focus();
      });
      pairChips.appendChild(chip);
    }

    connWrap.hidden = connList.length === 0;
    connChips.innerHTML = '';
    for (const svc of connList) {
      const ip = svc.addresses?.[0] || svc.host;
      const chip = document.createElement('button');
      chip.type = 'button';
      chip.className = 'mdns-chip tabular-nums';
      chip.innerHTML = `${ICONS.smartphone} <span>${ip}:${svc.port}</span>`;
      chip.addEventListener('click', () => {
        this.backdropEl.querySelector('#wiz-conn-host').value = ip;
        this.backdropEl.querySelector('#wiz-conn-port').value = String(svc.port);
      });
      connChips.appendChild(chip);
    }
  }

  _syncStepView() {
    const pill1 = this.backdropEl.querySelector('#wiz-pill-1');
    const pill2 = this.backdropEl.querySelector('#wiz-pill-2');
    const form1 = this.backdropEl.querySelector('#wiz-step1-form');
    const form2 = this.backdropEl.querySelector('#wiz-step2-form');

    pill1.className = `wizard-step-pill ${this.step === 1 ? 'is-current' : 'is-done'}`;
    pill2.className = `wizard-step-pill ${this.step === 2 ? 'is-current' : ''}`;
    form1.hidden = this.step !== 1;
    form2.hidden = this.step !== 2;
  }

  _setError(msg) {
    const el = this.backdropEl.querySelector('#wiz-error');
    el.hidden = !msg;
    el.textContent = msg || '';
  }

  _setBusy(busy) {
    this.busy = busy;
    const btn1 = this.backdropEl.querySelector('#wiz-pair-submit');
    const btn2 = this.backdropEl.querySelector('#wiz-conn-submit');
    btn1.disabled = busy;
    btn2.disabled = busy;
    btn1.querySelector('span').textContent = busy ? '正在配对…' : '开始配对';
    btn2.querySelector('span').textContent = busy ? '正在连接…' : '连接并立即镜像';
  }
}
